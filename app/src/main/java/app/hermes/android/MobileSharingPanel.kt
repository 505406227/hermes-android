package app.hermes.android

import android.Manifest
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.hermes.android.designsystem.HermesShimmerList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

@Composable
internal fun MobileSharingPanel(profile: String?) {
    SelfAppControlGuard.ProtectScreen()
    val account = DashboardSessions.get(LocalContext.current).account
    MobileReminderCancellationReview(account, includeExit = true)
    if (account == null || profile == null) {
        Text(
            when (LocalHermesLocale.current) {
                HermesLocale.ZH_CN -> if (account == null) "请先登录。" else "选择助手来管理共享。"
                HermesLocale.AR -> if (account == null) "سجّل الدخول أولًا." else "اختر مساعدًا لإدارة المشاركة."
                else -> if (account == null) "Sign in first." else "Choose an assistant to manage sharing."
            },
        )
        return
    }
    val context = LocalContext.current
    val source = remember(context) { LocalCalendarSource(context) }
    key(account, profile) { MobileSharingControls(account, profile, source) }
}

private enum class SharingOperation(
    val stopLabel: String,
) {
    Pair("取消配对"),
    ResetCorrupted("取消重置"),
    SwitchBackground("取消切换"),
    ListenGrants("暂停接收"),
    ListCalendars("取消读取"),
    Verify("取消核对"),
    Listen("暂停接收"),
    CleanupTemporary("停止等待"),
    RetryWithdrawal("停止等待"),
    Withdraw("停止等待"),
    WithdrawLegacy("停止等待"),
}

internal enum class BackgroundHolderRuntimeState {
    NONE,
    BOUND_IDLE,
    START_REQUESTED,
    RUNNING,
}

internal enum class BotBackgroundSlotState {
    NONE,
    ACTIVE_SELF,
    STARTING_SELF,
    BOUND_IDLE_SELF,
    READY_NOT_RUNNING,
    HELD_BY_OTHER,
    PAUSED_SELF,
}

internal data class MobileBackgroundAwareness(
    val slotState: BotBackgroundSlotState,
    val otherBgProfile: String? = null,
    val otherBgState: BackgroundHolderRuntimeState = BackgroundHolderRuntimeState.NONE,
)

internal fun resolveSubjectBackgroundState(
    subject: MobileGrantSubject?,
    activeRuntimeSubject: MobileGrantSubject?,
    pendingStartSubject: MobileGrantSubject?,
    currentBindingSubject: MobileGrantSubject?,
): BackgroundHolderRuntimeState =
    when {
        subject == null -> BackgroundHolderRuntimeState.NONE
        activeRuntimeSubject?.matches(subject) == true -> BackgroundHolderRuntimeState.RUNNING
        pendingStartSubject?.matches(subject) == true -> BackgroundHolderRuntimeState.START_REQUESTED
        currentBindingSubject?.matches(subject) == true -> BackgroundHolderRuntimeState.BOUND_IDLE
        else -> BackgroundHolderRuntimeState.NONE
    }

internal fun resolveOtherBackgroundHolder(
    selfSubject: MobileGrantSubject?,
    activeRuntimeSubject: MobileGrantSubject?,
    pendingStartSubject: MobileGrantSubject?,
    currentBindingSubject: MobileGrantSubject?,
): Pair<MobileGrantSubject?, BackgroundHolderRuntimeState> {
    val activeOther = activeRuntimeSubject?.takeIf { selfSubject == null || !it.matches(selfSubject) }
    if (activeOther != null) return activeOther to BackgroundHolderRuntimeState.RUNNING
    val pendingOther = pendingStartSubject?.takeIf { selfSubject == null || !it.matches(selfSubject) }
    if (pendingOther != null) return pendingOther to BackgroundHolderRuntimeState.START_REQUESTED
    val boundOther = currentBindingSubject?.takeIf { selfSubject == null || !it.matches(selfSubject) }
    if (boundOther != null) return boundOther to BackgroundHolderRuntimeState.BOUND_IDLE
    return null to BackgroundHolderRuntimeState.NONE
}

private fun formatOtherBotSlotPhrase(
    otherProfile: String,
    otherState: BackgroundHolderRuntimeState,
): String =
    when (otherState) {
        BackgroundHolderRuntimeState.RUNNING -> "「$otherProfile」正在后台接收"
        BackgroundHolderRuntimeState.START_REQUESTED -> "「$otherProfile」正在启动后台…"
        BackgroundHolderRuntimeState.BOUND_IDLE, BackgroundHolderRuntimeState.NONE ->
            "「$otherProfile」已保存，尚未开始接收"
    }

internal fun resolveMobileBackgroundAwareness(
    paired: Boolean,
    paused: Boolean,
    hasPersistentBgGrant: Boolean,
    bgServiceRunning: Boolean,
    otherBgProfile: String?,
    bgStartPending: Boolean = false,
    bgBoundIdle: Boolean = false,
    otherBgState: BackgroundHolderRuntimeState =
        if (otherBgProfile != null) BackgroundHolderRuntimeState.BOUND_IDLE else BackgroundHolderRuntimeState.NONE,
): MobileBackgroundAwareness {
    val effectiveOtherState = if (otherBgProfile == null) BackgroundHolderRuntimeState.NONE else otherBgState
    val state =
        when {
            !paired || !hasPersistentBgGrant -> BotBackgroundSlotState.NONE
            paused -> BotBackgroundSlotState.PAUSED_SELF
            bgServiceRunning -> BotBackgroundSlotState.ACTIVE_SELF
            otherBgProfile != null && effectiveOtherState == BackgroundHolderRuntimeState.RUNNING ->
                BotBackgroundSlotState.HELD_BY_OTHER
            bgStartPending -> BotBackgroundSlotState.STARTING_SELF
            otherBgProfile != null -> BotBackgroundSlotState.HELD_BY_OTHER
            bgBoundIdle -> BotBackgroundSlotState.BOUND_IDLE_SELF
            else -> BotBackgroundSlotState.READY_NOT_RUNNING
        }
    return MobileBackgroundAwareness(
        slotState = state,
        otherBgProfile = otherBgProfile,
        otherBgState = effectiveOtherState,
    )
}

internal fun formatMobileStateSummary(
    paired: Boolean,
    paused: Boolean,
    hasPersistentBgGrant: Boolean,
    bgServiceRunning: Boolean,
    otherBgProfile: String?,
    availability: SharingAvailability?,
    bgStartPending: Boolean = false,
    @Suppress("UNUSED_PARAMETER") bgBoundIdle: Boolean = false,
    otherBgState: BackgroundHolderRuntimeState =
        if (otherBgProfile != null) BackgroundHolderRuntimeState.BOUND_IDLE else BackgroundHolderRuntimeState.NONE,
): String {
    val otherNote = otherBgProfile?.let { formatOtherBotSlotPhrase(it, otherBgState) }
    val conditionPrefix =
        when (availability) {
            SharingAvailability.RateLimited -> "请求过于频繁"
            SharingAvailability.ServerBusy -> "服务器暂时繁忙"
            SharingAvailability.Offline -> "暂时离线"
            SharingAvailability.LoginRequired -> "登录已失效"
            else -> null
        }
    return when {
        paired && paused && otherNote != null -> "已配对 · 已暂停接收（$otherNote）"
        paired && paused -> "已配对 · 已暂停接收（授权设置已保留）"
        bgServiceRunning -> "已配对 · 后台接收中"
        paired && bgStartPending && !(otherBgState == BackgroundHolderRuntimeState.RUNNING && otherNote != null) ->
            "已配对 · 正在启动后台…"
        paired && otherNote != null && hasPersistentBgGrant -> {
            val detail = if (conditionPrefix != null) "$conditionPrefix，当前未接收" else "当前未接收"
            "已配对 · $detail（$otherNote）"
        }
        paired && conditionPrefix == "暂时离线" -> "已配对 · 暂时离线（已保留授权，联网后手动重连）"
        paired && conditionPrefix == "登录已失效" -> "已配对 · 登录已失效（重新登录后恢复）"
        paired && conditionPrefix != null -> "已配对 · $conditionPrefix"
        paired && otherNote != null -> "已配对 · 待命（$otherNote）"
        paired && hasPersistentBgGrant -> "已配对 · 已保存，尚未开始接收"
        paired -> "已配对 · 待命"
        availability == SharingAvailability.Offline -> "未配对 · 暂时离线"
        availability == SharingAvailability.RateLimited || availability == SharingAvailability.ServerBusy -> "未配对 · $conditionPrefix"
        else -> "未配对"
    }
}

internal fun formatMobileCapabilitiesSummary(
    paired: Boolean,
    activeCapabilityLabels: List<String>,
    grantedFolderCount: Int,
    awareness: MobileBackgroundAwareness,
): String =
    if (!paired) {
        if (grantedFolderCount == 0) "当前未开启任何手机能力" else "仅保留 $grantedFolderCount 个共享文件夹，未配对手机能力"
    } else {
        val parts =
            buildList {
                if (activeCapabilityLabels.isNotEmpty()) {
                    val bgTag =
                        when (awareness.slotState) {
                            BotBackgroundSlotState.ACTIVE_SELF -> "（后台接收中）"
                            BotBackgroundSlotState.STARTING_SELF -> "（正在启动…）"
                            BotBackgroundSlotState.BOUND_IDLE_SELF -> "（已保存，尚未开始接收）"
                            BotBackgroundSlotState.HELD_BY_OTHER -> "（已保存，当前未接收）"
                            BotBackgroundSlotState.PAUSED_SELF -> "（已暂停）"
                            BotBackgroundSlotState.READY_NOT_RUNNING -> "（已保存，尚未开始接收）"
                            BotBackgroundSlotState.NONE -> ""
                        }
                    val prefix = if (awareness.slotState == BotBackgroundSlotState.HELD_BY_OTHER) "已保存规则：" else "已允许："
                    add("$prefix${activeCapabilityLabels.joinToString("、")}$bgTag")
                } else {
                    add("当前能力权限为空，可按需开启")
                }
                if (grantedFolderCount > 0) add("共享文件夹 $grantedFolderCount 个")
            }
        parts.joinToString(" · ")
    }

internal fun formatPersistentBackgroundNotice(
    awareness: MobileBackgroundAwareness,
    @Suppress("UNUSED_PARAMETER") canSwitchBackground: Boolean,
): String =
    when (awareness.slotState) {
        BotBackgroundSlotState.ACTIVE_SELF ->
            "已开启持续后台授权，当前由本 Bot 在后台接收，可随时暂停或撤销。"
        BotBackgroundSlotState.STARTING_SELF ->
            "已保存持续后台授权，正在启动后台…"
        BotBackgroundSlotState.HELD_BY_OTHER -> {
            val holder = awareness.otherBgProfile ?: "其他 Bot"
            val holderPhrase = formatOtherBotSlotPhrase(holder, awareness.otherBgState)
            "已保存持续后台授权，当前$holderPhrase，本 Bot 不会自动接管。"
        }
        BotBackgroundSlotState.PAUSED_SELF ->
            "已保存持续后台授权，当前已暂停接收。"
        BotBackgroundSlotState.BOUND_IDLE_SELF, BotBackgroundSlotState.READY_NOT_RUNNING, BotBackgroundSlotState.NONE ->
            "已保存持续后台授权，当前尚未开始接收。"
    }

internal fun formatResumeWhileOtherRunningStatus(
    otherProfile: String,
    @Suppress("UNUSED_PARAMETER") switchButtonVisible: Boolean,
    otherState: BackgroundHolderRuntimeState = BackgroundHolderRuntimeState.BOUND_IDLE,
): String = "已取消暂停；${formatOtherBotSlotPhrase(otherProfile, otherState)}，本 Bot 尚未开始接收。"

internal fun formatBackgroundStartRequestedStatus(): String = "已取消暂停，正在启动后台…"

internal fun formatBackgroundStartRefusedStatus(): String = "已取消暂停，后台启动失败，当前未在后台接收。"

internal fun formatBackgroundSwitchResultStatus(
    result: BackgroundSwitchResult,
    previousProfile: String?,
): String {
    val prev = previousProfile ?: result.previousHolderProfile
    val prevName = prev ?: "原 Bot"
    val holderName = result.previousHolderProfile ?: prev ?: "其他 Bot"
    return when {
        result.outcome == BackgroundSlotOutcome.ACQUIRED && result.startRequested && result.stoppedPrevious ->
            "已停止「$prevName」（授权已保留），正在启动本 Bot…"
        result.outcome == BackgroundSlotOutcome.ACQUIRED && result.startRequested ->
            "正在启动本 Bot 后台接收…"
        result.outcome == BackgroundSlotOutcome.ACQUIRED && result.stoppedPrevious ->
            "已停止「$prevName」（授权已保留），但本 Bot 启动失败，当前未在后台接收。"
        result.outcome == BackgroundSlotOutcome.ACQUIRED ->
            "本 Bot 启动失败，当前未在后台接收。"
        result.outcome == BackgroundSlotOutcome.HELD_BY_OTHER_BOT && result.stoppedPrevious ->
            "已停止「$prevName」（授权已保留），当前由「${result.previousHolderProfile ?: "其他 Bot"}」占用后台，本 Bot 未接管。"
        result.outcome == BackgroundSlotOutcome.HELD_BY_OTHER_BOT ->
            "当前由「$holderName」占用后台，未切换。"
        result.stoppedPrevious && result.saveFailed ->
            "已停止「$prevName」（授权已保留），但本 Bot 保存失败，双方均未在后台接收。"
        result.stoppedPrevious ->
            "已停止「$prevName」（授权已保留），但本 Bot 启动失败，当前未在后台接收。"
        result.saveFailed ->
            "本 Bot 保存失败${prev?.let { "，未停止「$it」" }.orEmpty()}。"
        result.attached && !result.startRequested ->
            "本 Bot 启动失败，当前未在后台接收。"
        else ->
            "本 Bot 启动失败${prev?.let { "，未停止「$it」" }.orEmpty()}。"
    }
}

internal fun formatBackgroundSwitchFailureStatus(
    availability: SharingAvailability,
    previousProfile: String?,
    lastResult: BackgroundSwitchResult?,
    stoppedPrevious: Boolean,
    @Suppress("UNUSED_PARAMETER") errorMessage: String?,
): String {
    if (lastResult?.stoppedPrevious == true || stoppedPrevious) {
        return if (lastResult != null && lastResult.stoppedPrevious) {
            formatBackgroundSwitchResultStatus(lastResult, previousProfile)
        } else {
            val reason =
                when (availability) {
                    SharingAvailability.Offline -> "（网络未连接或服务器未响应）"
                    SharingAvailability.LoginRequired -> "（登录已失效，请重新登录）"
                    SharingAvailability.Denied -> "（当前账号无权使用此 Bot）"
                    else -> ""
                }
            "已停止「${previousProfile ?: "原 Bot"}」（授权已保留），本 Bot 切换失败，当前未在后台接收$reason。"
        }
    }
    val untouched = if (previousProfile != null) "未停止「$previousProfile」" else "未改动原有后台接收"
    return when (availability) {
        SharingAvailability.Offline ->
            "网络未连接或服务器未响应，未切换；$untouched。"
        SharingAvailability.LoginRequired ->
            "登录已失效，请重新登录，未切换；$untouched。"
        SharingAvailability.Denied ->
            "当前账号无权使用此 Bot，未切换；$untouched。"
        else ->
            availability.problem?.let { "$it；$untouched。" }
                ?: "切换失败；$untouched。"
    }
}

internal enum class SharingAvailability(
    val problem: String? = null,
) {
    Ready,
    ReadOnly("当前连接器 2.0.2 可共享忙闲和位置，不支持写入或核对推送设置。"),
    NotSupported("当前服务未提供兼容的手机连接器。"),
    Incompatible("手机连接器协议不兼容。"),
    UnverifiedVersion("尚未验证此连接器版本，暂不能共享。"),
    Starting("手机连接器尚未就绪，请稍后重新检查。"),
    InvalidScope("无法核实连接器的 Bot 名单，请重新检查。"),
    Unlisted("连接器未列出此 Bot，请检查配置或重新选择。"),
    LoginRequired("登录已失效，请重新登录。"),
    Denied("当前账号无权使用此 Bot 的共享功能。"),
    RateLimited("手机共享请求过于频繁，请稍后重新检查。"),
    ServerBusy("手机共享服务暂时繁忙，请稍后重新检查。"),
    Offline("暂时无法连接，请检查网络和服务器状态。"),
    ;

    val readable get() = this == Ready || this == ReadOnly
}

internal fun sharingAvailabilityFailure(error: Exception): SharingAvailability =
    when {
        error is MobileSetupProblem -> error.availability
        error is ServiceReadDeferred && error.issue == ServiceIssue.RATE_LIMITED -> SharingAvailability.RateLimited
        error is ServiceReadDeferred && error.issue == ServiceIssue.SERVER -> SharingAvailability.ServerBusy
        error is MobileConnectorProtocolException && error.httpCode == 429 -> SharingAvailability.RateLimited
        error is MobileConnectorProtocolException && error.httpCode == 503 && (error.retryAfterMs ?: 0L) > 0L ->
            SharingAvailability.ServerBusy
        error is ApiException && error.httpCode == 429 -> SharingAvailability.RateLimited
        error is ApiException && error.httpCode == 503 && (retryAfterMillis(error.retryAfterHeader, null) ?: 0L) > 0L ->
            SharingAvailability.ServerBusy
        error is MobileDeviceTokenRequiredException -> SharingAvailability.LoginRequired
        error is MobileDeviceTokenRejectedException -> SharingAvailability.Denied
        error is MobileConnectorMalformedResponseException -> SharingAvailability.Incompatible
        error is MobileConnectorProtocolException && error.httpCode == 401 -> SharingAvailability.LoginRequired
        error is MobileConnectorProtocolException && error.httpCode == 403 -> SharingAvailability.Denied
        error is MobileConnectorProtocolException && error.httpCode in listOf(404, 405, 501) ->
            SharingAvailability.NotSupported
        error is ApiException && error.httpCode == 401 -> SharingAvailability.LoginRequired
        error is ApiException && error.httpCode == 403 -> SharingAvailability.Denied
        error is ApiException && error.httpCode in listOf(404, 405, 501) -> SharingAvailability.NotSupported
        else -> SharingAvailability.Offline
    }

internal enum class MobileWithdrawalState(
    val summary: String,
) {
    Temporary("临时登记尚未确认撤销。原有共享文件夹未受影响。"),
    Stopped("此 Bot 的本机接收已停用。服务器撤销尚未确认。"),
    Confirmed("服务器已确认撤销。"),
    Unconfirmed("尚未确认此 Bot 在本机停用。"),
}

internal fun formatMobileWithdrawalFailureStatus(
    state: MobileWithdrawalState,
    error: Exception,
): String {
    val summary = state.summary
    if (error is UnreadableMobileGrantStoreException) return "$summary 本机授权记录已损坏，请手动重置后重新配对。"
    if (state == MobileWithdrawalState.Confirmed) return "$summary 请检查本机授权和共享文件夹。"
    val reason =
        when (val failure = sharingAvailabilityFailure(error)) {
            SharingAvailability.RateLimited -> "手机共享请求过于频繁。"
            SharingAvailability.ServerBusy -> "手机共享服务暂时繁忙。"
            SharingAvailability.LoginRequired -> return "$summary 登录已失效，请重新登录后手动重试。"
            SharingAvailability.Denied -> return "$summary 当前账号无权操作服务器登记，请检查权限。"
            SharingAvailability.Offline ->
                when {
                    error is MobileConnectorProtocolException &&
                        error.httpCode == 503 ||
                        error is ApiException &&
                        error.httpCode == 503 -> "手机共享服务暂时不可用。"
                    error is java.io.IOException && error !is MobileConnectorProtocolException -> "请检查与服务器的连接。"
                    else -> ""
                }
            else -> failure.problem.orEmpty()
        }
    val next =
        if (state == MobileWithdrawalState.Unconfirmed) {
            "请检查手机授权后手动撤销。"
        } else {
            "请稍后手动重试确认。"
        }
    return "$summary $reason$next"
}

internal suspend fun probeMobileSharing(read: suspend () -> String): SharingAvailability {
    val state =
        try {
            when (val version = read()) {
                "2.0.2" -> SharingAvailability.ReadOnly
                else -> if (supportsMobileActions(version)) SharingAvailability.Ready else SharingAvailability.UnverifiedVersion
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            sharingAvailabilityFailure(error)
        }
    currentCoroutineContext().ensureActive()
    return state
}

/** Protocol v2 probe driven by `protocol_version == 2` without hardcoding a 2.0.4 upper version wall. */
internal suspend fun probeMobileSharingV2(read: suspend () -> MobileSetupInfo): SharingAvailability {
    val state =
        try {
            val info = read()
            when {
                info.pluginVersion == "2.0.2" -> SharingAvailability.ReadOnly
                supportsMobileActions(info) -> SharingAvailability.Ready
                else -> SharingAvailability.UnverifiedVersion
            }
        } catch (_: MobileConnectorBusyException) {
            SharingAvailability.ServerBusy
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            sharingAvailabilityFailure(error)
        }
    currentCoroutineContext().ensureActive()
    return state
}

private val SharingOperation.withdrawalOnly: Boolean
    get() =
        when (this) {
            SharingOperation.Withdraw, SharingOperation.WithdrawLegacy,
            SharingOperation.CleanupTemporary, SharingOperation.RetryWithdrawal,
            -> true
            else -> false
        }

/** The slot may change while the confirmation is open. Leave its contents untouched on a type mismatch. */
internal fun MobileRegistration.dismissPanelReceipt(
    receiptId: String,
    expectedDeviceId: String,
): Boolean? =
    try {
        dismissUnverifiedReceipt(receiptId, expectedDeviceId)
    } catch (_: ClassCastException) {
        null
    }

private data class PendingReceiptDismissTarget(
    val receiptId: String,
    val deviceId: String,
    val accountIdentity: String,
    val serverOrigin: String,
    val profile: String,
    val reason: String?,
)

private class MobileConsent(
    val review: MobileCalendarReview,
    val calendar: String,
    val decision: CompletableDeferred<Boolean> = CompletableDeferred(),
)

private class ResultDeliveryPrompt(
    val capability: MobileCapability,
    val choice: CompletableDeferred<ResultDeliveryChoice> = CompletableDeferred(),
)

private class ForegroundActionConsent(
    val request: MobileClaimedRequest,
    val requireConfirmation: MobileGrantDecision.RequireConfirmation,
    val decision: CompletableDeferred<MobileForegroundActionDecision> = CompletableDeferred(),
)

private class SharingScope(
    val calendar: DeviceCalendar?,
    val location: Boolean,
) {
    init {
        require(calendar != null || location)
    }

    val description =
        listOfNotNull(
            calendar?.let { "${it.name} · 仅忙闲" },
            "位置".takeIf { location },
        ).joinToString("、")
}

private class ChatSelection(
    val plans: List<MobileChatPlan>,
    val scope: MobileActionScope,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MobileSharingControls(
    account: DashboardAccount,
    profile: String,
    source: MobileCalendarSource,
    locationSource: MobileLocationSource? = null,
) {
    val context = LocalContext.current
    val lifecycle = (LocalActivity.current as? LifecycleOwner)?.lifecycle ?: return
    val scope = rememberCoroutineScope()
    val phoneLock = remember(context) { AndroidPhoneLock(context) }
    val grantStore = remember(context) { MobileGrantStore.forContext(context) }
    val grantCoordinator = remember(grantStore) { MobileExecutionCoordinator(grantStore) }
    val storageBackend = remember(context) { AndroidStorageGrantBackend(context) }
    val folderManager = remember(storageBackend) { MultiFolderStorageManager(storageBackend) }
    val folderOwner = account.storage.identity
    val folderSiteKey =
        account.api.origin
            .toString()
            .removeSuffix("/")
    var grantedFolders by remember(account, profile) { mutableStateOf(emptyList<PersistedFolderGrant>()) }
    var folderStatus by remember(account, profile) { mutableStateOf<String?>(null) }
    var allFilesGranted by remember(context) { mutableStateOf(storageBackend.isAllFilesAccessGranted()) }
    val location = locationSource ?: remember(context) { LocalMobileLocationSource(context) }
    val consent = remember(account, profile) { MobileLocationConsent() }
    val chat = LocalMobileActions.current
    var selection by remember(account, profile) { mutableStateOf<ChatSelection?>(null) }
    val ledger = remember(account, profile) { MobileEffectLedger(context, account.storage, profile) }
    var actionStatus by remember(account, profile) { mutableStateOf<String?>(null) }
    var unconfirmedAction by remember(ledger) { mutableStateOf(ledger.unconfirmed) }
    var includeLocation by remember { mutableStateOf(false) }
    var replacing by remember { mutableStateOf<SharingScope?>(null) }
    var activeScope by remember { mutableStateOf<SharingScope?>(null) }
    val registration = remember(account, profile) { MobileRegistration(context, account.storage, profile, false) }
    val regRevision by MobileRegistration.revision.collectAsState()
    val receipts = remember(account, profile) { MobileReceiptLog(context, account.storage, profile) }
    val previous = remember(account) { LocalDataMigration(context).previousAccount(account.storage) }
    val legacy = remember(account, profile) { MobileRegistration(context, account.storage, profile, true) }
    var showPrevious by remember { mutableStateOf(false) }
    var confirmWithdraw by remember(account, profile) { mutableStateOf(false) }
    var confirmResetCorrupted by remember(account, profile) { mutableStateOf(false) }
    var confirmSwitchBgTarget by remember(account, profile) { mutableStateOf<MobileGrantSubject?>(null) }
    var dismissReceiptTarget by remember(account, profile) { mutableStateOf<PendingReceiptDismissTarget?>(null) }
    var unverifiableReceipts by remember(account, profile) { mutableStateOf<Map<String, Pair<String, String>>>(emptyMap()) }
    var calendars by remember { mutableStateOf(emptyList<DeviceCalendar>()) }
    val unconfirmed = "有共享结果尚未收到服务器回执。手机未保留结果内容，可先核对回执，绝不会代你重做操作。"

    fun idleStatus(): String? {
        val regStatus = registration.status
        return when {
            registration.withdrawalPending && regStatus != null -> regStatus
            receipts.hasPending -> unconfirmed.takeIf { registration.readablePendingReceiptIds() != null }
            else -> regStatus ?: legacy.status
        }
    }

    var status by remember { mutableStateOf(idleStatus()) }
    var operation by remember { mutableStateOf(SharingOperation.ListCalendars) }
    var availability by remember { mutableStateOf<SharingAvailability?>(null) }
    var verifiedProfile by remember { mutableStateOf<PhoneProfileAccess?>(null) }
    var readAfterGrant by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    var pending by remember { mutableStateOf<MobileConsent?>(null) }
    var pendingForegroundAction by remember { mutableStateOf<ForegroundActionConsent?>(null) }
    var pendingDelivery by remember(account, profile) { mutableStateOf<ResultDeliveryPrompt?>(null) }
    val deliveryWindow = remember(account, profile) { AtomicLong() }
    var job by remember { mutableStateOf<Job?>(null) }
    var userStopped by remember(account, profile) { mutableStateOf(false) }
    var pairRevision by remember(account, profile) { mutableStateOf(0) }
    var grantRevision by remember(account, profile) { mutableIntStateOf(0) }
    var bgRevision by remember(account, profile) { mutableIntStateOf(0) }
    var folderRefreshRevision by remember(account, profile) { mutableIntStateOf(0) }

    LaunchedEffect(account, profile, folderRefreshRevision) {
        if (folderRefreshRevision == 0) return@LaunchedEffect
        runCatching { withContext(Dispatchers.IO) { folderManager.listFolders(folderOwner, profile) } }
            .getOrNull()
            ?.let { grantedFolders = it }
    }

    DisposableEffect(grantStore, account, profile) {
        val sub = grantStore.addListener { grantRevision++ }
        onDispose { sub.close() }
    }

    fun currentSubject(): MobileGrantSubject? {
        val deviceId = registration.activeDeviceId ?: return null
        return MobileGrantSubject(
            serverOrigin =
                account.api.origin
                    .toString()
                    .removeSuffix("/"),
            accountIdentity = account.storage.identity,
            deviceId = deviceId,
            botProfile = profile,
        )
    }

    val locale = LocalHermesLocale.current
    val pendingReceiptIds =
        remember(account, profile, regRevision, pairRevision, job, pendingDelivery) { registration.readablePendingReceiptIds() }
    val unreadableResults = pendingReceiptIds == null

    fun readableNow(): Boolean {
        if (registration.readablePendingReceiptIds() != null) return true
        pairRevision++
        return false
    }

    LaunchedEffect(regRevision, pendingReceiptIds, registration.deviceId, pendingDelivery) {
        if (pendingReceiptIds == null) {
            unverifiableReceipts = emptyMap()
            dismissReceiptTarget = null
            confirmSwitchBgTarget = null
            confirmResetCorrupted = false
            pendingDelivery?.choice?.complete(ResultDeliveryChoice.CANCEL)
            return@LaunchedEffect
        }
        val liveIds = pendingReceiptIds.toSet()
        val liveDev = registration.deviceId
        unverifiableReceipts =
            unverifiableReceipts.filter { (id, info) -> id in liveIds && info.first == liveDev }
        val activeTarget = dismissReceiptTarget
        if (activeTarget != null && (activeTarget.receiptId !in liveIds || activeTarget.deviceId != liveDev)) {
            dismissReceiptTarget = null
        }
    }

    fun closeDelivery() {
        deliveryWindow.incrementAndGet()
        pendingDelivery?.choice?.complete(ResultDeliveryChoice.CANCEL)
        pendingDelivery = null
    }

    fun stop(explicitUserStop: Boolean = false) {
        closeDelivery()
        if (explicitUserStop) {
            userStopped = true
            val wasListening = operation == SharingOperation.Listen || operation == SharingOperation.ListenGrants
            if (wasListening) {
                if (registration.registered) {
                    registration.setPaused(true)
                    context.stopMobileProfile(account, profile, clearPersisted = false)
                } else {
                    context.stopMobileProfile(account, profile)
                }
            }
        }
        val stoppingJob = job
        val hadJob = stoppingJob != null
        job = null
        activeScope = null
        stoppingJob?.cancel()
        pending = null
        pendingForegroundAction?.decision?.complete(MobileForegroundActionDecision(approved = false))
        pendingForegroundAction = null
        consent.cancel()
        selection = null
        replacing = null
        showPrevious = false
        confirmWithdraw = false
        confirmResetCorrupted = false
        confirmSwitchBgTarget = null
        dismissReceiptTarget = null
        if (hadJob) includeLocation = false
        calendars = emptyList()
        if (hadJob) status = idleStatus()
    }

    val pairedSubject = remember(account, profile, pairRevision, regRevision) { currentSubject() }
    val activeGrants = remember(pairedSubject, grantRevision) { pairedSubject?.let { grantStore.activeGrantsFor(it) }.orEmpty() }
    val activeCapabilities =
        remember(activeGrants) {
            val now = System.currentTimeMillis()
            val denied = activeGrants.filter { it.duration == MobileGrantDuration.DENY }.mapTo(mutableSetOf()) { it.capability }
            activeGrants
                .filter { it.isPermittingAt(now) && it.capability !in denied }
                .map { it.capability }
                .distinct()
        }
    val hasActiveV2Grants = activeCapabilities.isNotEmpty()
    val hasPersistentGrant = remember(pairedSubject, grantRevision) { hasPersistentGrant(grantStore, pairedSubject) }
    val hasPersistentBgGrant = remember(pairedSubject, grantRevision) { hasPersistentBackgroundGrant(grantStore, pairedSubject) }
    val activeBgSubject by MobileConnectorBackgroundRegistry.activeRuntimeSubject.collectAsState()
    val pendingBgSubject by MobileConnectorBackgroundRegistry.pendingStartSubject.collectAsState()
    val currentBgBindingSubject =
        remember(pairedSubject, activeBgSubject, pendingBgSubject, pairRevision, regRevision, grantRevision, bgRevision) {
            MobileConnectorBackgroundRegistry.currentBinding()?.takeIf { it.current }?.subject
        }
    val selfBgState =
        remember(pairedSubject, activeBgSubject, pendingBgSubject, currentBgBindingSubject) {
            resolveSubjectBackgroundState(
                subject = pairedSubject,
                activeRuntimeSubject = activeBgSubject,
                pendingStartSubject = pendingBgSubject,
                currentBindingSubject = currentBgBindingSubject,
            )
        }
    val bgServiceRunning = selfBgState == BackgroundHolderRuntimeState.RUNNING
    val bgStartPending = selfBgState == BackgroundHolderRuntimeState.START_REQUESTED
    val bgBoundIdle = selfBgState == BackgroundHolderRuntimeState.BOUND_IDLE
    val (otherBgSubject, otherBgState) =
        remember(pairedSubject, activeBgSubject, pendingBgSubject, currentBgBindingSubject) {
            resolveOtherBackgroundHolder(
                selfSubject = pairedSubject,
                activeRuntimeSubject = activeBgSubject,
                pendingStartSubject = pendingBgSubject,
                currentBindingSubject = currentBgBindingSubject,
            )
        }
    val bgAwareness =
        remember(
            pairedSubject,
            registration.paused,
            hasPersistentBgGrant,
            bgServiceRunning,
            bgStartPending,
            bgBoundIdle,
            otherBgSubject,
            otherBgState,
        ) {
            resolveMobileBackgroundAwareness(
                paired = pairedSubject != null,
                paused = registration.paused,
                hasPersistentBgGrant = hasPersistentBgGrant,
                bgServiceRunning = bgServiceRunning,
                otherBgProfile = otherBgSubject?.botProfile,
                bgStartPending = bgStartPending,
                bgBoundIdle = bgBoundIdle,
                otherBgState = otherBgState,
            )
        }
    var sawSelfStartPending by remember(account, profile) { mutableStateOf(false) }
    LaunchedEffect(bgServiceRunning, bgStartPending) {
        if (bgStartPending) sawSelfStartPending = true
        val isSelfStartingStatus =
            status == formatBackgroundStartRequestedStatus() ||
                status?.contains("正在启动本 Bot") == true
        if (isSelfStartingStatus && (bgServiceRunning || (sawSelfStartPending && !bgStartPending))) {
            status = idleStatus()
            sawSelfStartPending = false
        } else if (!bgStartPending) {
            sawSelfStartPending = false
        }
    }
    val recoverySubject =
        remember(account, profile, pairRevision, regRevision) {
            val regPrefs = context.applicationContext.accountPreferences("calendar_registration", account.storage.identity)
            val deviceId =
                registration.activeDeviceId
                    ?: registration.deviceId
                    ?: regPrefs.getString("current:$profile", null)?.takeIf(String::isNotBlank)
            deviceId?.let {
                MobileGrantSubject(
                    serverOrigin =
                        account.api.origin
                            .toString()
                            .removeSuffix("/"),
                    accountIdentity = account.storage.identity,
                    deviceId = it,
                    botProfile = profile,
                )
            }
        }
    val hasCorruptedGrantStore =
        remember(recoverySubject, grantRevision) {
            recoverySubject != null && grantStore.isUnreadable(recoverySubject)
        }
    val needsExplicitRepair =
        registration.retired ||
            registration.withdrawn ||
            (pairedSubject != null && grantStore.isRetired(pairedSubject))

    fun syncFolderChangeToGrants(
        removedTreeUri: String? = null,
        remainingFolders: List<PersistedFolderGrant>,
    ) {
        val subject = pairedSubject ?: return
        val fileGrants = grantStore.activeGrantsFor(subject).filter { it.capability == MobileCapability.FILES }
        for (grant in fileGrants) {
            if (grant.dataScope.fileAccessTier != FileAccessTier.SPECIFIC_FOLDERS) continue
            var updated = grant
            if (removedTreeUri != null && removedTreeUri in updated.dataScope.fileRoots) {
                val nextRoots = updated.dataScope.fileRoots - removedTreeUri
                if (nextRoots.isEmpty()) {
                    runCatching { grantCoordinator.revokeGrant(subject, updated.grantId) }
                        .onFailure { err ->
                            folderStatus =
                                "目录权限已更新，但未能同步撤回手机文件授权：" +
                                (err.message ?: "请检查授权状态后重试")
                        }
                    continue
                }
                updated = updated.copy(dataScope = updated.dataScope.copy(fileRoots = nextRoots))
            }
            val writableRoots = remainingFolders.filter { it.writable }.mapTo(mutableSetOf()) { it.treeUri }
            if (updated.dataScope.fileRoots.none { it in writableRoots }) {
                val readOnlyOps = updated.allowedOperations.filterNot { it.isMutating }.toSet()
                if (readOnlyOps.isEmpty()) {
                    runCatching { grantCoordinator.revokeGrant(subject, updated.grantId) }
                        .onFailure { err ->
                            folderStatus =
                                "目录权限已更新，但未能同步撤回手机文件授权：" +
                                (err.message ?: "请检查授权状态后重试")
                        }
                    continue
                }
                updated = updated.copy(allowedOperations = readOnlyOps)
            }
            if (updated != grant) {
                runCatching { grantCoordinator.updateGrant(updated) }
            }
        }
    }

    LaunchedEffect(account, profile, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val report = withContext(Dispatchers.IO) { folderManager.reconcile(folderOwner, profile) }
            grantedFolders = report.activeFolders
            allFilesGranted = report.allFilesAccessGranted
        }
    }

    var folderAttempt by remember(account, profile) { mutableStateOf<DeliveryPermission?>(null) }
    val folderPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            val valid = folderAttempt
            folderAttempt = null
            if (uri != null && (valid == null || !valid())) {
                folderStatus = "原 Bot 的授权已变化，请重新选择。"
            } else if (uri != null && valid != null) {
                if (!isSafeSharedFolderTreeUri(context, uri)) {
                    folderStatus = "不允许选择应用私有目录，请选择外部共享文件夹。"
                    return@rememberLauncherForActivityResult
                }
                val label = formatSafFolderLabel(uri.toString())
                val folders = PhoneFolders(context)
                val synced =
                    runCatching {
                        val added =
                            runCatching {
                                folderManager.grantFolder(
                                    owner = folderOwner,
                                    profile = profile,
                                    treeUri = uri.toString(),
                                    label = label,
                                    writable = true,
                                    siteKey = folderSiteKey,
                                    allowBatchWrites = false,
                                    valid = valid,
                                )
                            }.getOrElse {
                                folderManager.grantFolder(
                                    owner = folderOwner,
                                    profile = profile,
                                    treeUri = uri.toString(),
                                    label = label,
                                    writable = false,
                                    siteKey = folderSiteKey,
                                    allowBatchWrites = false,
                                    valid = valid,
                                )
                            }
                        val existing = folders.folder(folderOwner, profile, folderSiteKey)
                        if (existing == null || existing.uri == uri) {
                            folders.choose(folderOwner, profile, uri, edit = added.writable, site = folderSiteKey, valid = valid)
                        }
                        added
                    }
                synced
                    .onSuccess {
                        runCatching { account.api.nativeGateway.forgetPhoneAccess(profile) }
                        grantedFolders = folderManager.listFolders(folderOwner, profile)
                        val modeText = if (it.writable) "可读写" else "只读"
                        folderStatus = "已授权文件夹「${it.label}」（$modeText）"
                    }.onFailure {
                        folderStatus = "无法持久化该文件夹权限，请重新选择。"
                    }
            }
        }

    DisposableEffect(lifecycle, account, profile) {
        val detach =
            account.attachView {
                context.stopMobileProfile(account, profile)
                stop()
            }
        val lock =
            phoneLock.observe {
                if (!phoneLock.unlocked()) closeDelivery()
                val subject = currentSubject()
                if (shouldTeardownConnectorOnScreenLock(
                        windowAllowScreenLocked = false,
                        store = grantStore,
                        subject = subject,
                    )
                ) {
                    stop()
                }
            }
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) {
                    closeDelivery()
                    val handoff =
                        !registration.paused &&
                            (operation == SharingOperation.Listen || operation == SharingOperation.ListenGrants) &&
                            registration.readablePendingReceiptIds() != null &&
                            shouldHandoffToBackgroundService(
                                explicitlyStopped = userStopped,
                                windowActive = job?.isActive == true,
                                windowAllowBackground = false,
                                store = grantStore,
                                subject = currentSubject(),
                            )
                    if (handoff) {
                        currentSubject()?.let {
                            runCatching { MobileConnectorBackgroundService.startIfEligible(context, it) }
                        }
                    }
                    stop()
                }
            }
        lifecycle.addObserver(observer)
        onDispose {
            closeDelivery()
            detach()
            lock.close()
            lifecycle.removeObserver(observer)
            val handoff =
                !registration.paused &&
                    (operation == SharingOperation.Listen || operation == SharingOperation.ListenGrants) &&
                    registration.readablePendingReceiptIds() != null &&
                    shouldHandoffToBackgroundService(
                        explicitlyStopped = userStopped,
                        windowActive = job?.isActive == true,
                        windowAllowBackground = false,
                        store = grantStore,
                        subject = currentSubject(),
                    )
            if (handoff) {
                currentSubject()?.let {
                    runCatching { MobileConnectorBackgroundService.startIfEligible(context, it) }
                }
            }
            stop()
        }
    }

    // This read-only check cannot grant permission, register a device or touch the calendar or location.
    // Never gate withdrawal or verification of earlier requests on the result.
    val probeBlocked =
        remember(account, profile, regRevision, pairRevision, hasCorruptedGrantStore, job) {
            unreadableResults || registration.withdrawalPending || (receipts.hasPending && !hasCorruptedGrantStore)
        }
    LaunchedEffect(account, profile, lifecycle, attempt, job, probeBlocked) {
        if (job != null || probeBlocked) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val session = MobileSharingSession(context, account, profile, null, source, phone = phoneLock)
            val result = probeMobileSharingV2(session::checkAvailabilityV2)
            ensureActive()
            if (job == null && lifecycle.currentState == Lifecycle.State.RESUMED) {
                availability = result
                verifiedProfile = session.verifiedProfile?.takeIf { result.readable && it.current }
                if (status != null &&
                    (
                        SharingAvailability.entries.any { it.problem == status } ||
                            status == "上次临时登记尚未确认撤销，请先撤销。手机不会继续执行请求。"
                    )
                ) {
                    status = idleStatus()
                }
                if (!result.readable) {
                    calendars = emptyList()
                    includeLocation = false
                }
            }
        }
    }

    fun load() {
        if (job != null || availability?.readable != true || registration.withdrawalPending || receipts.hasPending) return
        operation = SharingOperation.ListCalendars
        status = null
        var launchedJob: Job? = null
        launchedJob =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    calendars = withContext(Dispatchers.IO) { source.calendars() }
                    status = if (calendars.isEmpty()) "没有可读取的日历" else idleStatus()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    status = "日历暂时无法读取"
                } finally {
                    if (job === launchedJob) {
                        job = null
                    }
                }
            }
        job = launchedJob
        launchedJob.start()
    }

    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (it) readAfterGrant = true else status = "未允许读取日历"
        }
    LaunchedEffect(readAfterGrant, availability) {
        if (readAfterGrant && availability != null) {
            readAfterGrant = false
            if (source.permitted()) load()
        }
    }

    fun enableLocation() {
        includeLocation = location.permission() != null
        status = if (includeLocation) idleStatus() else "请开启定位并允许在使用时访问位置"
    }

    val locationPermission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            enableLocation()
        }

    fun start(
        action: SharingOperation,
        selection: SharingScope? = null,
        switchTarget: MobileGrantSubject? = null,
    ) {
        if (job != null || lifecycle.currentState != Lifecycle.State.RESUMED) return
        if (!action.withdrawalOnly && !readableNow()) return
        require((action == SharingOperation.Listen) == (selection != null))
        val subjectNow = currentSubject()
        if ((action == SharingOperation.Listen || action == SharingOperation.ListenGrants) && subjectNow != null && registration.paused) {
            status = "当前已暂停此 Bot 的接收；请先点击「恢复接收」后再开始。"
            return
        }
        if (action == SharingOperation.Listen && selection != null && subjectNow != null) {
            val deniedCap =
                when {
                    selection.calendar != null && isCapabilityExplicitlyDenied(grantStore, subjectNow, MobileCapability.CALENDAR) ->
                        MobileCapability.CALENDAR
                    selection.location && isCapabilityExplicitlyDenied(grantStore, subjectNow, MobileCapability.LOCATION) ->
                        MobileCapability.LOCATION
                    else -> null
                }
            if (deniedCap != null) {
                status = "已为该 Bot 设置拒绝「${deniedCap.label}」请求；如需使用，请先在下方手机授权规则中主动修改。"
                return
            }
        }
        val activeWindow = deliveryWindow.get()
        val selected = selection?.calendar
        val flow =
            if (selection?.location == true) {
                if (location.permission() == null) {
                    includeLocation = false
                    status = "位置权限已变化，请重新选择共享范围"
                    return
                }
                consent.flow(location) { status = it }
            } else {
                null
            }
        activeScope = selection
        operation = action
        userStopped = false
        val withdrawPrevious = action == SharingOperation.WithdrawLegacy
        calendars = emptyList()
        status =
            when (action) {
                SharingOperation.Pair -> "正在与服务器配对本机…"
                SharingOperation.ResetCorrupted -> "正在重置已损坏的授权记录并重新配对…"
                SharingOperation.SwitchBackground -> "正在切换到当前 Bot 后台接收…"
                SharingOperation.CleanupTemporary -> "正在确认临时登记撤销…"
                SharingOperation.RetryWithdrawal -> "正在确认服务器撤销…"
                SharingOperation.Withdraw, SharingOperation.WithdrawLegacy -> "正在撤销此 Bot 的手机授权…"
                else -> null
            }
        var launchedJob: Job? = null
        var activeSwitchSession: MobileSharingSession? = null
        launchedJob =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    chat?.stopAndWait(profile)
                    if (!action.withdrawalOnly && !readableNow()) return@launch
                    val livePolicy = resolveActionWindowPolicy(grantStore, currentSubject())
                    val session =
                        MobileSharingSession(
                            context = context,
                            account = account,
                            profile = profile,
                            calendar = selected,
                            source = source,
                            location = flow,
                            phone = phoneLock,
                            grantStore = grantStore,
                            grantCoordinator = grantCoordinator,
                            allowBackground = livePolicy.allowBackground,
                            allowScreenLocked = livePolicy.allowScreenLocked,
                            grantDrivenListening = action == SharingOperation.ListenGrants,
                            deliveryInForeground = { deliveryWindow.get() == activeWindow && phoneLock.unlocked() },
                            reviewDelivery = { capability ->
                                if (lifecycle.currentState != Lifecycle.State.RESUMED || deliveryWindow.get() != activeWindow) {
                                    ResultDeliveryChoice.CANCEL
                                } else {
                                    val prompt = ResultDeliveryPrompt(capability)
                                    val subject = currentSubject()
                                    val revoke =
                                        grantStore.addListener { changed ->
                                            if (changed == null || changed == subject) prompt.choice.complete(ResultDeliveryChoice.CANCEL)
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
                                val consentRequest = ForegroundActionConsent(req, requireConfirm)
                                pendingForegroundAction = consentRequest
                                try {
                                    consentRequest.decision.await()
                                } finally {
                                    pendingForegroundAction = null
                                }
                            },
                        )
                    if (action == SharingOperation.Pair) {
                        session.pairDeviceForGrants()
                        pairRevision++
                        bgRevision++
                        status =
                            if (session.lastBackgroundSlotOutcome == BackgroundSlotOutcome.HELD_BY_OTHER_BOT) {
                                "本机已配对，当前权限为空。当前由「${session.lastBackgroundSlotHolderProfile ?: "其他 Bot"}」占用后台。"
                            } else {
                                "本机已配对，当前权限为空。可按需开启日历、提醒、位置或文件夹权限。"
                            }
                        return@launch
                    }
                    if (action == SharingOperation.SwitchBackground) {
                        activeSwitchSession = session
                        val result = session.switchBackgroundToCurrentBot(switchTarget)
                        bgRevision++
                        pairRevision++
                        val prevProfile =
                            result.previousHolderProfile
                                ?: if (result.stoppedPrevious) switchTarget?.botProfile else null
                        status = formatBackgroundSwitchResultStatus(result, prevProfile)
                        return@launch
                    }
                    if (action == SharingOperation.ResetCorrupted) {
                        session.resetCorruptedSubjectForEmptyPairing()
                        pairRevision++
                        grantRevision++
                        status = "已重置此 Bot 的损坏授权记录并完成空权限配对，请按需重新开启。"
                        return@launch
                    }
                    if (action == SharingOperation.Verify) {
                        unverifiableReceipts = emptyMap()
                        dismissReceiptTarget = null
                        val report = session.verifyPending()
                        unverifiableReceipts =
                            report.items
                                .filter { it.status == MobileReceiptVerificationStatus.CONFIRMED_UNVERIFIABLE }
                                .associate { it.receiptId to (report.deviceId to it.detail) }
                        val settledCount = report.settledIds.size
                        val unvCount = report.unverifiableIds.size
                        val retryCount = report.retryableIds.size
                        status =
                            when {
                                !receipts.hasPending -> idleStatus()
                                unvCount > 0 && retryCount > 0 ->
                                    "已核对 $settledCount 条。$unvCount 条暂时查不到结果，请自行核对后再决定是否关闭提示。" +
                                        "另有 $retryCount 条暂时无法核对。"
                                unvCount > 0 ->
                                    "$unvCount 条暂时查不到结果。请自行核对后再决定是否关闭提示。"
                                retryCount > 0 ->
                                    "有 $retryCount 条暂时无法核对。请稍后重试。"
                                else -> idleStatus()
                            }
                        if (!registration.hasPendingReceipts) attempt++
                        return@launch
                    }
                    if (action == SharingOperation.CleanupTemporary) {
                        session.cleanupTemporaryRegistration()
                        pairRevision++
                        status = "已确认临时登记撤销，原有共享文件夹不受影响。"
                        return@launch
                    }
                    if (action == SharingOperation.RetryWithdrawal) {
                        session.retryServerWithdrawalConfirmation()
                        pairRevision++
                        status = "已确认服务器撤销。"
                        return@launch
                    }
                    session.run({ status = it }, withdrawPrevious) { review ->
                        val request = MobileConsent(review, requireNotNull(selected).name)
                        pending = request
                        try {
                            request.decision.await()
                        } finally {
                            pending = null
                        }
                    }
                    pairRevision++
                    bgRevision++
                    if (action == SharingOperation.Withdraw) {
                        includeLocation = false
                        calendars = emptyList()
                        status =
                            if (registration.readablePendingReceiptIds() == null) {
                                null
                            } else {
                                "已永久撤销此 Bot 的手机授权与共享目录。如需再次使用，请手动重新配对。"
                            }
                    } else if (session.lastBackgroundSlotOutcome == BackgroundSlotOutcome.HELD_BY_OTHER_BOT) {
                        val holder = session.lastBackgroundSlotHolderProfile ?: "其他 Bot"
                        val resolved =
                            resolveOtherBackgroundHolder(
                                selfSubject = currentSubject(),
                                activeRuntimeSubject = MobileConnectorBackgroundRegistry.activeRuntimeSubject.value,
                                pendingStartSubject = MobileConnectorBackgroundRegistry.pendingStartSubject.value,
                                currentBindingSubject =
                                    MobileConnectorBackgroundRegistry.currentBinding()?.takeIf { it.current }?.subject,
                            )
                        val holderState =
                            if (resolved.first?.botProfile == holder) {
                                resolved.second
                            } else {
                                BackgroundHolderRuntimeState.BOUND_IDLE
                            }
                        status = "已结束本次前台接收；当前${formatOtherBotSlotPhrase(holder, holderState)}，本 Bot 尚未接管后台。"
                    } else if (session.lastBackgroundSlotOutcome == BackgroundSlotOutcome.START_REFUSED) {
                        status = "已结束本次前台接收；本 Bot 的后台接收未能启动，当前未在后台运行。"
                    } else {
                        status = idleStatus()
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: MissingMobileBinding) {
                    status =
                        when (action) {
                            SharingOperation.ResetCorrupted -> "已尝试停用本机状态，但缺少原设备密钥，无法确认服务器空权限配对，请检查后重试。"
                            SharingOperation.CleanupTemporary -> "缺少原设备密钥，无法确认临时登记是否已在服务器撤销；原有共享文件夹未受影响。"
                            SharingOperation.RetryWithdrawal -> "缺少原设备密钥，无法确认服务器撤销，请在服务器检查。"
                            SharingOperation.SwitchBackground ->
                                formatBackgroundSwitchFailureStatus(
                                    availability = SharingAvailability.Denied,
                                    previousProfile = switchTarget?.botProfile,
                                    lastResult = activeSwitchSession?.lastBackgroundSwitchResult,
                                    stoppedPrevious = activeSwitchSession?.lastBackgroundSwitchStoppedPrevious == true,
                                    errorMessage = "缺少原设备密钥",
                                )
                            else -> "本机授权与目录已停用，但缺少原设备密钥，无法确认服务器登记，请在服务器检查。"
                        }
                } catch (error: Exception) {
                    status =
                        when {
                            action == SharingOperation.Verify ->
                                when (val fail = sharingAvailabilityFailure(error)) {
                                    SharingAvailability.RateLimited, SharingAvailability.ServerBusy -> "上次结果仍待核对。${fail.problem}"
                                    SharingAvailability.LoginRequired -> "登录已失效，请重新登录后再核对上次结果。"
                                    SharingAvailability.Denied -> "当前账号无权核对服务器回执，请检查权限后重试。"
                                    else ->
                                        when {
                                            error is IllegalStateException -> "共享状态已变化，请重新核对上次结果。"
                                            error is MobileConnectorProtocolException &&
                                                error.httpCode == 503 ||
                                                error is ApiException &&
                                                error.httpCode == 503 ->
                                                "上次结果仍待核对。手机共享服务暂时不可用。"
                                            else -> "暂时无法核对上次结果，请检查网络后重试。"
                                        }
                                }
                            action == SharingOperation.CleanupTemporary ||
                                action == SharingOperation.RetryWithdrawal ||
                                action == SharingOperation.Withdraw ->
                                formatMobileWithdrawalFailureStatus(
                                    state =
                                        when {
                                            action == SharingOperation.CleanupTemporary -> MobileWithdrawalState.Temporary
                                            registration.withdrawn -> MobileWithdrawalState.Confirmed
                                            registration.permanentWithdrawalPending -> MobileWithdrawalState.Stopped
                                            else -> MobileWithdrawalState.Unconfirmed
                                        },
                                    error = error,
                                )
                            action == SharingOperation.ResetCorrupted ->
                                when (val fail = sharingAvailabilityFailure(error)) {
                                    SharingAvailability.Offline -> "已尝试停用损坏授权；网络未连接或服务器未响应，空权限配对未完成，联网后可重试。"
                                    SharingAvailability.LoginRequired -> "已尝试停用损坏授权；登录已失效，请重新登录后重试空权限配对。"
                                    SharingAvailability.Denied -> "已尝试停用损坏授权；当前账号无权操作服务器登记，请检查权限后重试。"
                                    else -> fail.problem ?: "重置或配对未完成，请检查网络和状态后重试。"
                                }
                            action == SharingOperation.SwitchBackground ->
                                formatBackgroundSwitchFailureStatus(
                                    availability = sharingAvailabilityFailure(error),
                                    previousProfile = switchTarget?.botProfile,
                                    lastResult = activeSwitchSession?.lastBackgroundSwitchResult,
                                    stoppedPrevious = activeSwitchSession?.lastBackgroundSwitchStoppedPrevious == true,
                                    errorMessage = error.message,
                                )
                            action == SharingOperation.Pair ->
                                when (val fail = sharingAvailabilityFailure(error)) {
                                    SharingAvailability.Offline -> "网络未连接或服务器未响应，配对状态未知。请检查网络后手动重新配对。"
                                    SharingAvailability.LoginRequired -> "登录已失效，请重新登录后再配对。"
                                    else -> fail.problem ?: "配对未完成，请检查网络和权限后重试。"
                                }
                            withdrawPrevious && legacy.withdrawalPending -> legacy.status ?: "未能确认旧版共享是否已撤销，请重试。"
                            registration.withdrawalPending || receipts.hasPending -> idleStatus()
                            error.message == "已有共享任务正在处理" -> "另一个页面正在处理手机共享，请先停止该操作后再试。"
                            error is MobileSetupProblem -> error.explanation.ifBlank { error.availability.problem ?: "当前无法启用手机共享。" }
                            else ->
                                when (val fail = sharingAvailabilityFailure(error)) {
                                    SharingAvailability.LoginRequired -> "登录已失效，请重新登录。本机授权配置已保留。"
                                    SharingAvailability.Denied -> "当前账号无权使用此 Bot，或配对已失效，请检查权限或重新配对。"
                                    SharingAvailability.Offline -> "网络暂时断开，本机授权已保留。恢复后请手动重连，不会自动重发旧请求。"
                                    else -> fail.problem ?: "共享已暂停，请检查网络和系统权限。"
                                }
                        }
                } finally {
                    unconfirmedAction = ledger.unconfirmed
                    folderRefreshRevision++
                    if (action == SharingOperation.ResetCorrupted) {
                        pairRevision++
                        grantRevision++
                    }
                    if (action == SharingOperation.SwitchBackground) {
                        bgRevision++
                    }
                    if (job === launchedJob) {
                        activeScope = null
                        job = null
                    }
                }
            }
        job = launchedJob
        launchedJob.start()
    }

    fun listen(calendar: DeviceCalendar?) {
        if (availability?.readable != true || registration.withdrawalPending || receipts.hasPending || needsExplicitRepair) return
        val subjectNow = currentSubject()
        if (subjectNow != null && registration.paused) {
            status = "当前已暂停此 Bot 的接收；请先点击「恢复接收」后再开始。"
            return
        }
        if (subjectNow != null) {
            val deniedCap =
                when {
                    calendar != null && isCapabilityExplicitlyDenied(grantStore, subjectNow, MobileCapability.CALENDAR) ->
                        MobileCapability.CALENDAR
                    includeLocation && isCapabilityExplicitlyDenied(grantStore, subjectNow, MobileCapability.LOCATION) ->
                        MobileCapability.LOCATION
                    else -> null
                }
            if (deniedCap != null) {
                status = "已为该 Bot 设置拒绝「${deniedCap.label}」请求；如需使用，请先在下方手机授权规则中主动修改。"
                return
            }
        }
        val next = SharingScope(calendar, includeLocation)
        if (registration.deviceId == null || registration.withdrawn) {
            start(SharingOperation.Listen, next)
        } else {
            replacing = next
        }
    }

    val canSwitchBackground =
        pairedSubject != null &&
            !registration.paused &&
            otherBgSubject != null &&
            hasPersistentBgGrant &&
            availability == SharingAvailability.Ready
    val stateSummary =
        when {
            registration.temporaryCleanupPending -> "临时登记待确认撤销 · 原有共享文件夹未受影响"
            registration.permanentWithdrawalPending -> "撤销待服务器确认 · 本机已立即停用，不会自动恢复"
            registration.withdrawalPending -> "当前私聊正在使用临时登记"
            unreadableResults && registration.withdrawn -> locale.receiptText("已撤销授权", "Access revoked", "تم إلغاء الإذن")
            unreadableResults && registration.paused -> locale.receiptText("已暂停接收", "Receiving paused", "تم إيقاف الاستقبال مؤقتًا")
            unreadableResults -> locale.receiptText("无法核对上次结果", "Unable to check the last result", "تعذّر التحقق من النتيجة السابقة")
            hasCorruptedGrantStore -> "授权记录已损坏 · 需手动重置并重新配对（权限从空开始）"
            registration.retired -> "已停用 · 需手动重新配对（权限从空开始）"
            registration.withdrawn -> "已永久撤销 · 需手动重新配对（权限从空开始）"
            registration.incompletePairing -> "配对未完成 · 服务器状态未确认"
            job != null -> "本页正在处理：${operation.stopLabel.removePrefix("取消").removePrefix("暂停").removePrefix("停止")}"
            else ->
                formatMobileStateSummary(
                    paired = pairedSubject != null,
                    paused = registration.paused,
                    hasPersistentBgGrant = hasPersistentBgGrant,
                    bgServiceRunning = bgServiceRunning,
                    otherBgProfile = otherBgSubject?.botProfile,
                    availability = availability,
                    bgStartPending = bgStartPending,
                    bgBoundIdle = bgBoundIdle,
                    otherBgState = otherBgState,
                )
        }
    val capabilitiesSummary =
        formatMobileCapabilitiesSummary(
            paired = pairedSubject != null,
            activeCapabilityLabels = activeCapabilities.map { it.label },
            grantedFolderCount = grantedFolders.size,
            awareness = bgAwareness,
        )
    val cardTone =
        when {
            registration.withdrawalPending ||
                hasCorruptedGrantStore ||
                registration.retired ||
                registration.incompletePairing -> HermesBadgeTone.Warning
            availability == SharingAvailability.RateLimited ||
                availability == SharingAvailability.ServerBusy ||
                availability == SharingAvailability.Offline ||
                availability == SharingAvailability.LoginRequired ||
                availability == SharingAvailability.Denied -> HermesBadgeTone.Warning
            else -> HermesBadgeTone.Neutral
        }

    SettingsSectionHeader("${account.api.origin.host} · $profile")
    Column(modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
        SettingsNoticeCard(
            text = "仅此服务器上的 $profile 可向本机申请操作。\n状态：$stateSummary\n范围：$capabilitiesSummary",
            tone = cardTone,
        )
    }
    if (unreadableResults) {
        SettingsNoticeCard(
            text =
                locale.receiptText(
                    "上次操作的记录无法读取，这个 Bot 暂不能接收新操作。请在手机上核对结果，不会重发。",
                    "The last record is unreadable. This bot can’t take new actions. Check your phone. Nothing will be resent.",
                    "تعذّرت قراءة السجل الأخير. لا يمكن لهذا المساعد تلقّي إجراءات جديدة. تحقّق من النتيجة على هاتفك. لن نعيد الإرسال.",
                ),
            tone = HermesBadgeTone.Warning,
        )
    }
    status?.takeIf { !unreadableResults || operation.withdrawalOnly }?.let {
        Text(
            it,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    actionStatus?.let {
        Text(
            it,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    val unconfirmedCoveredByPendingReceipt =
        remember(account, profile, unconfirmedAction, pendingReceiptIds, registration.deviceId, regRevision) {
            val expected = unconfirmedAction
            val liveDev = registration.deviceId
            if (expected == null || liveDev == null || pendingReceiptIds.isNullOrEmpty()) {
                false
            } else {
                runCatching { existingMobileBinding(account.storage, profile, previous = false) }
                    .getOrNull()
                    ?.takeIf { it.id == liveDev }
                    ?.let { b -> pendingReceiptIds.any { id -> b.effectKeyForRequestId(profile, id) == expected } } == true
            }
        }
    unconfirmedAction?.takeUnless { unreadableResults || unconfirmedCoveredByPendingReceipt }?.let { expected ->
        Text("上次操作或回执未确认。请核对本机日历或应用提醒，手机不会自动重做。")
        TextButton(enabled = job == null, onClick = {
            if (readableNow() && ledger.settle(expected)) {
                unconfirmedAction = null
                actionStatus = null
            }
        }) { Text("已自行核对，关闭提示") }
    }
    activeScope?.let { Text(it.description) }
    if (job == null) {
        if (!pendingReceiptIds.isNullOrEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!registration.withdrawalPending) {
                    OutlinedButton(onClick = { start(SharingOperation.Verify) }) { Text("核对共享结果") }
                }
                pendingReceiptIds.forEach { receiptId ->
                    val liveDevice = registration.deviceId
                    val verifiedUnverifiable =
                        unverifiableReceipts[receiptId]?.takeIf { it.first == liveDevice }
                    val canDismissThisItem =
                        liveDevice != null &&
                            (verifiedUnverifiable != null || registration.withdrawn || registration.withdrawalPending)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val label =
                            if (verifiedUnverifiable != null) {
                                "待核回执 $receiptId · ${verifiedUnverifiable.second}"
                            } else {
                                "待核回执 $receiptId"
                            }
                        Text(label, style = MaterialTheme.typography.bodySmall)
                        if (canDismissThisItem && liveDevice != null) {
                            TextButton(
                                onClick = {
                                    dismissReceiptTarget =
                                        PendingReceiptDismissTarget(
                                            receiptId = receiptId,
                                            deviceId = liveDevice,
                                            accountIdentity = account.storage.identity,
                                            serverOrigin =
                                                account.api.origin
                                                    .toString()
                                                    .removeSuffix("/"),
                                            profile = profile,
                                            reason = verifiedUnverifiable?.second,
                                        )
                                },
                                modifier =
                                    Modifier.semantics {
                                        contentDescription = "已自行核对，关闭回执 $receiptId 的提示"
                                    },
                            ) { Text("已自行核对，关闭此条提示") }
                        }
                    }
                }
            }
        }
        if (registration.withdrawalPending) {
            when {
                registration.temporaryCleanupPending ->
                    OutlinedButton(onClick = { start(SharingOperation.CleanupTemporary) }) {
                        Text("重试确认临时登记撤销")
                    }
                registration.permanentWithdrawalPending ->
                    OutlinedButton(onClick = { start(SharingOperation.RetryWithdrawal) }) {
                        Text("重试确认服务端撤销")
                    }
                else -> Text("当前私聊正在使用临时登记", style = MaterialTheme.typography.bodySmall)
            }
        } else if (unreadableResults) {
            if (pairedSubject != null && !registration.paused) {
                OutlinedButton(onClick = {
                    if (DashboardSessions.currentAccount() !== account ||
                        registration.activeDeviceId != pairedSubject.deviceId ||
                        registration.readablePendingReceiptIds() != null
                    ) {
                        return@OutlinedButton
                    }
                    registration.setPaused(true)
                    context.stopMobileProfile(account, profile, clearPersisted = false)
                    bgRevision++
                }) { Text(locale.receiptText("暂停接收", "Pause receiving", "إيقاف الاستقبال مؤقتًا")) }
            }
        } else if (hasCorruptedGrantStore) {
            if (availability == SharingAvailability.Ready) {
                OutlinedButton(onClick = { confirmResetCorrupted = true }) {
                    Text("重置损坏授权并重新配对（权限从空开始）")
                }
            } else {
                Text(
                    "授权记录已损坏，本机权限已全部停用。连接器就绪后可手动重置并重新配对。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else if (!receipts.hasPending && availability?.readable == true) {
            if (needsExplicitRepair) {
                if (availability == SharingAvailability.Ready) {
                    OutlinedButton(onClick = { start(SharingOperation.Pair) }) {
                        Text("重新配对本机（权限从空开始）")
                    }
                }
            } else {
                if (pairedSubject == null && availability == SharingAvailability.Ready) {
                    OutlinedButton(onClick = { start(SharingOperation.Pair) }) {
                        Text(if (registration.incompletePairing) "重新配对本机" else "配对本机")
                    }
                } else if (pairedSubject != null) {
                    if (registration.paused) {
                        OutlinedButton(onClick = {
                            if (!readableNow()) return@OutlinedButton
                            registration.setPaused(false)
                            val bgEligibility =
                                evaluateConnectorBackgroundEligibility(
                                    store = grantStore,
                                    subject = pairedSubject,
                                    screenUnlocked = phoneLock.unlocked(),
                                    writableCalendarIds = readAndroidWritableCalendarIds(context),
                                )
                            val (currentOtherBg, currentOtherState) =
                                resolveOtherBackgroundHolder(
                                    selfSubject = pairedSubject,
                                    activeRuntimeSubject = MobileConnectorBackgroundRegistry.activeRuntimeSubject.value,
                                    pendingStartSubject = MobileConnectorBackgroundRegistry.pendingStartSubject.value,
                                    currentBindingSubject =
                                        MobileConnectorBackgroundRegistry.currentBinding()?.takeIf { it.current }?.subject,
                                )
                            val otherBgOccupied = currentOtherBg != null
                            val switchButtonVisible =
                                otherBgOccupied && hasPersistentBgGrant && availability == SharingAvailability.Ready
                            val bgStartRequested =
                                if (bgEligibility.canRunNow && !otherBgOccupied) {
                                    runCatching {
                                        MobileConnectorBackgroundService.startIfEligible(context, pairedSubject)
                                    }.getOrDefault(false)
                                } else {
                                    false
                                }
                            bgRevision++
                            when {
                                bgStartRequested -> status = formatBackgroundStartRequestedStatus()
                                currentOtherBg != null ->
                                    status =
                                        formatResumeWhileOtherRunningStatus(
                                            currentOtherBg.botProfile,
                                            switchButtonVisible,
                                            currentOtherState,
                                        )
                                bgEligibility.canRunNow -> status = formatBackgroundStartRefusedStatus()
                                hasActiveV2Grants && availability == SharingAvailability.Ready ->
                                    start(SharingOperation.ListenGrants)
                                else -> status = "已恢复授权状态，可按需开启权限并开始接收。"
                            }
                        }) { Text("恢复接收") }
                    } else if (bgServiceRunning || bgStartPending) {
                        OutlinedButton(onClick = {
                            registration.setPaused(true)
                            context.stopMobileProfile(account, profile, clearPersisted = false)
                            bgRevision++
                            status =
                                if (bgServiceRunning) {
                                    "已暂停后台接收，授权设置已保留，可随时恢复。"
                                } else {
                                    "已取消启动并暂停接收，授权已保留，可随时恢复。"
                                }
                        }) { Text(if (bgServiceRunning) "暂停后台接收" else "取消启动并暂停") }
                    } else {
                        if (canSwitchBackground) {
                            OutlinedButton(onClick = { confirmSwitchBgTarget = otherBgSubject }) {
                                Text("切换到当前 Bot 接收")
                            }
                        }
                        if (hasActiveV2Grants && availability == SharingAvailability.Ready) {
                            OutlinedButton(onClick = { start(SharingOperation.ListenGrants) }) {
                                Text("按当前授权开始接收")
                            }
                        }
                    }
                }
                ProfileSettingSwitch(
                    title = "接收位置请求",
                    checked = includeLocation,
                    onCheckedChange = { enabled ->
                        when {
                            !enabled -> includeLocation = false
                            location.permission() != null -> enableLocation()
                            else ->
                                locationPermission.launch(
                                    arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION),
                                )
                        }
                    },
                )
                if (includeLocation) {
                    OutlinedButton(onClick = { listen(null) }) { Text("仅接收位置请求") }
                }
                OutlinedButton(onClick = {
                    if (source.permitted()) load() else permission.launch(Manifest.permission.READ_CALENDAR)
                }) { Text("选择日历 · 仅共享忙闲") }
                for (calendar in calendars) {
                    OutlinedButton(onClick = { listen(calendar) }) {
                        Text(if (includeLocation) "开始接收 · ${calendar.name} 和位置" else "开始接收 · ${calendar.name}")
                    }
                }
            }
        }
        if (!unreadableResults && (!receipts.hasPending || hasCorruptedGrantStore) && !registration.withdrawalPending) {
            if (availability == null) HermesShimmerList(count = 2, lines = 2)
            availability?.problem?.let { Text(it) }
            if (availability != null) {
                val services = account.api.services
                val target = services.mobileSetupTarget()
                val setup = rememberServiceState(services, target)
                val retryAt = setup.retryAtMs?.takeIf { setup.issue == ServiceIssue.RATE_LIMITED || services.isServerDelayed(target) }
                val wait = rememberServerRetryHint(retryAt)
                TextButton(
                    enabled = wait == null,
                    onClick = {
                        availability = null
                        attempt++
                    },
                ) { Text(wait ?: if (availability == SharingAvailability.Offline) "手动重连" else "重新检查连接") }
            }
            if (!hasCorruptedGrantStore && !receipts.hasPending && !needsExplicitRepair && unconfirmedAction == null) {
                MobileActionControls(chat != null && availability == SharingAvailability.Ready, checking = availability == null) { scope ->
                    val subjectNow = currentSubject()
                    val requiredCap = scope.requiredCapability()
                    if (isCapabilityExplicitlyDenied(grantStore, subjectNow, requiredCap)) {
                        actionStatus = "已为该 Bot 设置拒绝「${requiredCap.label}」请求；如需使用，请先在下方手机授权规则中主动修改。"
                        return@MobileActionControls
                    }
                    if (subjectNow != null && registration.paused) {
                        actionStatus = "当前已暂停此 Bot 的接收；请先点击「恢复接收」后再进入私聊。"
                        return@MobileActionControls
                    }
                    val plans =
                        listOfNotNull(
                            chat?.prepare(account, profile),
                            chat?.prepare(account, profile, newChat = true),
                        )
                    if (availability == SharingAvailability.Ready && plans.isNotEmpty()) {
                        selection = ChatSelection(plans, scope)
                        actionStatus = null
                    } else {
                        actionStatus = "请先核对 Bot 权限和私聊草稿，再重新选择。"
                    }
                }
            }
        }
        val canPermanentRevoke =
            !registration.withdrawalPending &&
                (
                    (registration.deviceId != null && !registration.withdrawn) ||
                        hasActiveV2Grants ||
                        grantedFolders.isNotEmpty()
                )
        if (canPermanentRevoke) {
            TextButton(onClick = { confirmWithdraw = true }) {
                Text("永久撤销此 Bot 的手机授权")
            }
        }
        if (previous != null && !legacy.withdrawn) {
            TextButton(onClick = { showPrevious = true }) { Text("撤销旧版共享权限") }
        }
        SettingsSectionHeader("共享文件夹")
        val guidance = storageChannelGuidance(StorageDistributionChannel.DIRECT_SIDELOAD_OR_ENTERPRISE)
        Text(guidance.explanation, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        folderStatus?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(
                enabled =
                    folderAttempt == null &&
                        verifiedProfile?.current == true &&
                        !hasCorruptedGrantStore &&
                        !needsExplicitRepair &&
                        !registration.withdrawalPending,
                onClick = {
                    val access = verifiedProfile ?: return@OutlinedButton
                    val original = MobileProfileSessions.capture(folderSiteKey, folderOwner, profile)
                    folderAttempt = {
                        access.current &&
                            original.current &&
                            account.storage.identity == folderOwner &&
                            account.api.reminderOwner(account.storage.key) == account.reminderOwner
                    }
                    try {
                        folderPicker.launch(null)
                    } catch (_: RuntimeException) {
                        folderAttempt = null
                        folderStatus = "无法打开系统文件选择器。"
                    }
                },
            ) { Text("添加授权文件夹") }
            TextButton(onClick = {
                val launcher = AndroidSystemPermissionLauncher(context)
                val plan =
                    SystemPermissionRouter.planIntents(
                        packageName = context.packageName,
                        request = SystemPermissionRequest(SystemPermissionDestination.ALL_FILES_ACCESS),
                    )
                val result = launcher.launch(plan)
                if (result is SystemPermissionLaunchResult.Failed) {
                    folderStatus = result.reason
                }
            }) {
                Text(if (allFilesGranted) "所有文件权限：已开启" else "前往所有文件权限")
            }
        }
        for (folder in grantedFolders) {
            Row(modifier = Modifier.fillMaxWidth()) {
                Text(
                    "${folder.label} · ${if (folder.writable) "读写" else "只读"}",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                if (folder.writable) {
                    TextButton(
                        onClick = {
                            val folders = PhoneFolders(context)
                            val revokeError =
                                folders
                                    .folder(folderOwner, profile, serverOrigin = folderSiteKey)
                                    ?.takeIf { it.uri.toString() == folder.treeUri }
                                    ?.let { current ->
                                        PhonePermissions.dismiss(current)
                                        runCatching { folders.revokeWrites(current) }.exceptionOrNull()
                                    }
                            if (revokeError != null) {
                                folderStatus = "无法将「${folder.label}」降为只读：${revokeError.message ?: "请重试"}"
                                return@TextButton
                            }
                            folderManager.downgradeFolderToReadOnly(folder.id)
                            runCatching { account.api.nativeGateway.forgetPhoneAccess(profile) }
                            val remaining = folderManager.listFolders(folderOwner, profile)
                            grantedFolders = remaining
                            syncFolderChangeToGrants(remainingFolders = remaining)
                            folderStatus = "已将「${folder.label}」降为只读"
                        },
                        modifier =
                            Modifier.semantics {
                                contentDescription = "将「${folder.label}」文件夹改为只读"
                            },
                    ) { Text("改只读") }
                }
                TextButton(
                    onClick = {
                        val folders = PhoneFolders(context)
                        val removeError =
                            folders
                                .folder(folderOwner, profile, serverOrigin = folderSiteKey)
                                ?.takeIf { it.uri.toString() == folder.treeUri }
                                ?.let { current ->
                                    PhonePermissions.dismiss(current)
                                    runCatching { folders.remove(current) }.exceptionOrNull()
                                }
                        if (removeError != null) {
                            folderStatus = "无法撤销「${folder.label}」目录授权：${removeError.message ?: "请重试"}"
                            return@TextButton
                        }
                        folderManager.revokeFolder(folder.id)
                        runCatching { account.api.nativeGateway.forgetPhoneAccess(profile) }
                        val remaining = folderManager.listFolders(folderOwner, profile)
                        grantedFolders = remaining
                        syncFolderChangeToGrants(removedTreeUri = folder.treeUri, remainingFolders = remaining)
                        folderStatus = "已撤销「${folder.label}」目录授权"
                    },
                    modifier =
                        Modifier.semantics {
                            contentDescription = "撤销「${folder.label}」文件夹授权"
                        },
                ) { Text("撤销") }
            }
        }
        MobilePushCheck(account, profile, availability == SharingAvailability.Ready) {
            MobileSharingSession(context, account, profile, null, source).checkServerPush()
        }
    } else {
        OutlinedButton(onClick = { stop(explicitUserStop = true) }) { Text(operation.stopLabel) }
    }
    MobileReminderList(account, profile, verifiedProfile)
    val secureProps = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    consent.Dialogs(account.api.origin.host, profile)
    selection?.let { choice ->
        var selected by remember(choice) { mutableStateOf(choice.plans.singleOrNull()) }
        val plan = selected
        LaunchedEffect(choice) {
            choice.plans
                .first()
                .access
                .awaitRevocation()
            if (selection === choice) {
                selection = null
                actionStatus = "Bot 权限已变化，请重新选择。"
            }
        }
        val choiceHasPersistentGrant =
            hasPersistentGrant(grantStore, pairedSubject, scope = choice.scope)
        val choiceHasPersistentBgGrant =
            hasPersistentBackgroundGrant(grantStore, pairedSubject, scope = choice.scope)
        SettingsConfirmDialog(
            title = "选择 $profile 的私聊",
            confirmLabel = if (choiceHasPersistentGrant) "前往私聊并持续接收" else "前往私聊",
            cancelLabel = "取消",
            confirmEnabled = chat != null && plan?.available() == true && availability == SharingAvailability.Ready,
            properties = secureProps,
            body = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${account.api.origin.host} · $profile\n${choice.scope.label}")
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (option in choice.plans) {
                            HermesFilterChip(
                                option.label,
                                selected = plan === option,
                                enabled = option.available(),
                                onClick = { selected = option },
                            )
                        }
                    }
                    Text(
                        when {
                            choiceHasPersistentBgGrant ->
                                formatPersistentBackgroundNotice(
                                    awareness = bgAwareness,
                                    canSwitchBackground = canSwitchBackground,
                                )
                            choiceHasPersistentGrant ->
                                "已启用持续前台授权登记。当前仅在应用前台接收申请，离开或锁屏后会暂停接收，随时可恢复或永久撤销。"
                            else ->
                                "新私聊会保留原稿，先打开此 Bot 的新私聊草稿。\n\n" +
                                    "当前仅在所选私聊前台接收申请，每次操作都会单独确认。结果将返回发起申请的会话。\n\n" +
                                    "离开私聊、锁屏或停止后尝试撤销临时登记；已设置的日程和提醒会保留。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            onConfirm = {
                selection = null
                val subjectNow = currentSubject()
                val requiredCap = choice.scope.requiredCapability()
                if (isCapabilityExplicitlyDenied(grantStore, subjectNow, requiredCap)) {
                    actionStatus = "已为该 Bot 设置拒绝「${requiredCap.label}」请求；如需使用，请先在下方手机授权规则中主动修改。"
                    return@SettingsConfirmDialog
                }
                if (subjectNow != null && registration.paused) {
                    actionStatus = "当前已暂停此 Bot 的接收；请先点击「恢复接收」后再进入私聊。"
                    return@SettingsConfirmDialog
                }
                val resolvedPolicy = resolveActionWindowPolicy(grantStore, subjectNow, scope = choice.scope)
                val persistentMode =
                    hasPersistentGrant(grantStore, subjectNow, scope = choice.scope) || resolvedPolicy.isIndefinite
                if (plan == null ||
                    availability != SharingAvailability.Ready ||
                    needsExplicitRepair ||
                    registration.withdrawalPending ||
                    receipts.hasPending ||
                    ledger.unconfirmed != null ||
                    chat?.start(
                        plan = plan,
                        scope = choice.scope,
                        windowPolicy = resolvedPolicy,
                        unlocked = phoneLock::unlocked,
                        revocationCheck = {
                            !persistentMode ||
                                isChatGrantSessionAlive(
                                    grantStore,
                                    grantCoordinator,
                                    currentSubject(),
                                    screenUnlocked = phoneLock.unlocked(),
                                    scope = choice.scope,
                                )
                        },
                        persistentRegistration = persistentMode,
                    ) != true
                ) {
                    actionStatus = "当前无法在该私聊接收申请，请核对权限与未完成的操作。"
                }
            },
            onDismiss = { selection = null },
        )
    }
    replacing?.let { next ->
        SettingsConfirmDialog(
            title = "替换 $profile 的共享范围？",
            impact = "${account.api.origin.host}\n\n${next.description}\n\n原有请求和结果可能失效。",
            confirmLabel = "替换并接收",
            cancelLabel = "取消",
            properties = secureProps,
            onConfirm = {
                replacing = null
                start(SharingOperation.Listen, next)
            },
            onDismiss = { replacing = null },
        )
    }
    if (showPrevious) {
        SettingsConfirmDialog(
            title = "撤销旧版共享权限？",
            impact =
                "${account.api.origin.host} · ${account.api.authProvider.orEmpty()} · $profile\n" +
                    "仅在此前用同一账号向此 Bot 共享过日历时继续。服务器可能保留或新增一条没有权限的设备记录。",
            confirmLabel = "撤销",
            cancelLabel = "取消",
            destructive = true,
            properties = secureProps,
            onConfirm = {
                showPrevious = false
                start(SharingOperation.WithdrawLegacy)
            },
            onDismiss = { showPrevious = false },
        )
    }
    pending?.let { request ->
        val range = request.review.range
        val seconds = secondsRemaining(request.review.deadline)
        val format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX").withZone(range.zone)
        val from = format.format(Instant.ofEpochMilli(range.start))
        val until = format.format(Instant.ofEpochMilli(range.end))
        SettingsConfirmDialog(
            title = "向 $profile 共享本次忙闲？",
            impact = "${account.api.origin.host} · ${request.calendar}\n$from\n至 $until\n仅发送忙闲和时区 · $seconds 秒",
            confirmLabel = "仅允许这次",
            cancelLabel = "拒绝",
            confirmEnabled = seconds > 0L,
            properties = secureProps,
            onConfirm = { request.decision.complete(true) },
            onDismiss = { request.decision.complete(false) },
        )
    }
    pendingDelivery?.takeUnless { unreadableResults }?.let { prompt ->
        SettingsConfirmDialog(
            title = "服务器还没有确认结果",
            confirmLabel = "发送原结果",
            cancelLabel = "关闭",
            properties = secureProps,
            body = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${account.api.origin.host} · $profile · ${prompt.capability.label}")
                    Text("手机操作已完成。再次发送原结果不会重做操作，可能触发后续通知。")
                    Text("关闭后只能核对回执。")
                    TextButton(onClick = {
                        prompt.choice.complete(if (readableNow()) ResultDeliveryChoice.CHECK else ResultDeliveryChoice.CANCEL)
                    }) { Text("仅核对") }
                }
            },
            onConfirm = {
                prompt.choice.complete(if (readableNow()) ResultDeliveryChoice.RESUBMIT else ResultDeliveryChoice.CANCEL)
            },
            onDismiss = { prompt.choice.complete(ResultDeliveryChoice.CANCEL) },
        )
    }
    confirmSwitchBgTarget?.let { target ->
        SettingsConfirmDialog(
            title = "切换到 $profile 后台接收？",
            confirmLabel = "确认切换",
            cancelLabel = "取消",
            properties = secureProps,
            body = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val targetState =
                        resolveSubjectBackgroundState(
                            subject = target,
                            activeRuntimeSubject = activeBgSubject,
                            pendingStartSubject = pendingBgSubject,
                            currentBindingSubject = currentBgBindingSubject,
                        )
                    val stopLine =
                        when (targetState) {
                            BackgroundHolderRuntimeState.RUNNING ->
                                "• 将停止「${target.botProfile}」当前的后台接收与进行中任务\n"
                            BackgroundHolderRuntimeState.START_REQUESTED ->
                                "• 将取消「${target.botProfile}」正在进行的后台启动\n"
                            BackgroundHolderRuntimeState.BOUND_IDLE, BackgroundHolderRuntimeState.NONE ->
                                "• 将替换「${target.botProfile}」当前的后台绑定（当前尚未运行）\n"
                        }
                    Text(
                        "${account.api.origin.host} · $profile\n\n" +
                            stopLine +
                            "• 不会删除「${target.botProfile}」已保存的授权规则，也不会合并权限\n" +
                            "• 确认后将尝试启动「$profile」的后台接收",
                    )
                }
            },
            onConfirm = {
                confirmSwitchBgTarget = null
                start(SharingOperation.SwitchBackground, switchTarget = target)
            },
            onDismiss = { confirmSwitchBgTarget = null },
        )
    }
    if (confirmResetCorrupted && pendingReceiptIds != null) {
        val pendingNote =
            if (pendingReceiptIds.isNotEmpty()) {
                "\n• 同时作废 ${pendingReceiptIds.size} 条旧待核回执，未确认操作不会重做或重发"
            } else {
                ""
            }
        val folderNote =
            if (grantedFolders.isNotEmpty()) {
                "\n• 不影响已单独管理的 ${grantedFolders.size} 个共享文件夹"
            } else {
                ""
            }
        SettingsConfirmDialog(
            title = "重置 $profile 的已损坏授权记录？",
            confirmLabel = "确认重置并配对",
            cancelLabel = "取消",
            destructive = true,
            properties = secureProps,
            body = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "${account.api.origin.host} · $profile\n\n" +
                            "• 仅重置当前服务器上的「$profile」在本机的已损坏授权记录\n" +
                            "• 立即停止此 Bot 当前所有进行中请求，不会恢复旧授权" +
                            pendingNote +
                            "\n• 向服务器重新完成空权限配对，所有手机权限从空开始" +
                            folderNote +
                            "\n• 不影响其他 Bot、其他账号或其他服务器；若配对失败可稍后重试",
                    )
                }
            },
            onConfirm = {
                confirmResetCorrupted = false
                start(SharingOperation.ResetCorrupted)
            },
            onDismiss = { confirmResetCorrupted = false },
        )
    }
    if (confirmWithdraw) {
        val folderNote =
            if (grantedFolders.isNotEmpty()) "\n• 同时收回此 Bot 的 ${grantedFolders.size} 个共享文件夹（不影响其他 Bot 或账号）" else ""
        val pendingNote =
            if (receipts.hasPending || unconfirmedAction != null) {
                "\n• 当前有未确认的操作或回执记录，撤销后将保留核对记录，不会代你重做"
            } else {
                ""
            }
        SettingsConfirmDialog(
            title = "永久撤销 $profile 的手机授权？",
            confirmLabel = "确认永久撤销",
            cancelLabel = "取消",
            destructive = true,
            properties = secureProps,
            body = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "${account.api.origin.host} · $profile\n\n" +
                            "• 立即停止本机接收与后台运行，清空此 Bot 的全部手机权限" +
                            folderNote +
                            pendingNote +
                            "\n• 若当前离线，本机立即失效，联网后可再确认服务器撤销\n" +
                            if (unreadableResults) {
                                locale.receiptText(
                                    "• 记录无法读取时不能重新配对。以后重新配对时，所有权限都会从空开始。",
                                    "• Pairing is blocked while the record is unreadable. A new pairing starts with no access.",
                                    "• يتعذّر الإقران ما دام السجل غير مقروء. يبدأ أي إقران جديد بلا أذونات.",
                                )
                            } else {
                                "• 撤销后需手动重新配对，且所有权限都会从空开始"
                            },
                    )
                }
            },
            onConfirm = {
                confirmWithdraw = false
                start(SharingOperation.Withdraw)
            },
            onDismiss = { confirmWithdraw = false },
        )
    }
    dismissReceiptTarget?.let { target ->
        SettingsConfirmDialog(
            title = "关闭此条未确认回执提示？",
            impact =
                "回执编号：${target.receiptId}" +
                    (target.reason?.let { "\n原因：$it" } ?: "") +
                    "\n\n仅在你已自行检查手机日历或应用提醒后关闭。" +
                    "此操作不会把该条视为已确认成功，不会重做或重发旧操作，也不影响其他待核回执、暂停状态、目录或授权。",
            confirmLabel = "确认关闭",
            cancelLabel = "取消",
            properties = secureProps,
            onConfirm = {
                dismissReceiptTarget = null
                val currentOrigin =
                    account.api.origin
                        .toString()
                        .removeSuffix("/")
                if (account.storage.identity != target.accountIdentity ||
                    currentOrigin != target.serverOrigin ||
                    profile != target.profile ||
                    registration.deviceId != target.deviceId
                ) {
                    status = "账号、服务器或设备已变化，未关闭该回执提示。"
                    return@SettingsConfirmDialog
                }
                val subject =
                    MobileGrantSubject(
                        serverOrigin = target.serverOrigin,
                        accountIdentity = target.accountIdentity,
                        deviceId = target.deviceId,
                        botProfile = target.profile,
                    )
                val dismissed =
                    registration.dismissPanelReceipt(target.receiptId, target.deviceId) ?: run {
                        pairRevision++
                        return@SettingsConfirmDialog
                    }
                var tombstoneWarning = ""
                if (dismissed) {
                    val tombstoneError =
                        runCatching { grantStore.recordRevokedRequests(subject, listOf(target.receiptId)) }.exceptionOrNull()
                    if (tombstoneError != null) {
                        tombstoneWarning = "（注意：本机授权记录已损坏，未持久化该回执的作废标记，请先重置授权并重新配对。）"
                    }
                    val matchingBinding =
                        runCatching { existingMobileBinding(account.storage, profile, previous = false) }
                            .getOrNull()
                            ?.takeIf { it.id == target.deviceId }
                    val matchingEffectKey = matchingBinding?.effectKeyForRequestId(profile, target.receiptId)
                    if (matchingEffectKey != null && ledger.settle(matchingEffectKey)) {
                        unconfirmedAction = ledger.unconfirmed
                        actionStatus = null
                    }
                }
                unverifiableReceipts = unverifiableReceipts - target.receiptId
                if (dismissed) {
                    val remaining =
                        registration.readablePendingReceiptIds() ?: run {
                            pairRevision++
                            return@SettingsConfirmDialog
                        }
                    status =
                        if (remaining.isNotEmpty()) {
                            "已关闭回执 ${target.receiptId} 的提示（未视为成功，不会重做或重发）；" +
                                "另有 ${remaining.size} 条待核回执已保留。$tombstoneWarning"
                        } else {
                            "已关闭回执 ${target.receiptId} 的提示（未视为成功，不会重做或重发）。$tombstoneWarning"
                        }
                    if (remaining.isEmpty()) attempt++
                }
            },
            onDismiss = { dismissReceiptTarget = null },
        )
    }
    pendingForegroundAction?.let { fg ->
        MobileForegroundActionConfirmDialog(
            host = account.api.origin.host,
            profile = profile,
            request = fg.request,
            requireConfirmation = fg.requireConfirmation,
            properties = secureProps,
            onDecision = { fg.decision.complete(it) },
        )
    }
}
