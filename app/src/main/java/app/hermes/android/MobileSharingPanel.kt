package app.hermes.android

import android.Manifest
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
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
    val account = DashboardSessions.get(LocalContext.current).account
    if (account == null || profile == null) {
        Text("请先登录并选择 Bot")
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
    ListenGrants("停止自主授权接收"),
    ListCalendars("取消读取"),
    Verify("取消核对"),
    Listen("停止接收"),
    Withdraw("停止等待"),
    WithdrawLegacy("停止等待"),
}

internal enum class SharingAvailability(val problem: String? = null) {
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
    Offline("暂时无法连接，请检查网络和服务器状态。"),
    ;

    val readable get() = this == Ready || this == ReadOnly
}

internal fun sharingAvailabilityFailure(error: Exception): SharingAvailability =
    when {
        error is MobileSetupProblem -> error.availability
        error is MobileDeviceTokenRequiredException -> SharingAvailability.LoginRequired
        error is MobileDeviceTokenRejectedException -> SharingAvailability.Denied
        error is MobileConnectorProtocolException && error.httpCode == 401 -> SharingAvailability.LoginRequired
        error is MobileConnectorProtocolException && error.httpCode == 403 -> SharingAvailability.Denied
        error is MobileConnectorProtocolException && error.httpCode in listOf(404, 405, 501) ->
            SharingAvailability.NotSupported
        error is ApiException && error.httpCode == 401 -> SharingAvailability.LoginRequired
        error is ApiException && error.httpCode == 403 -> SharingAvailability.Denied
        error is ApiException && error.httpCode in listOf(404, 405, 501) -> SharingAvailability.NotSupported
        else -> SharingAvailability.Offline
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
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            sharingAvailabilityFailure(error)
        }
    currentCoroutineContext().ensureActive()
    return state
}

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
    val decision: CompletableDeferred<Boolean> = CompletableDeferred(),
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
    val folderSiteKey = account.api.origin.toString().removeSuffix("/")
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
    val receipts = remember(account, profile) { MobileReceiptLog(context, account.storage, profile) }
    val previous = remember(account) { LocalDataMigration(context).previousAccount(account.storage) }
    val legacy = remember(account, profile) { MobileRegistration(context, account.storage, profile, true) }
    var showPrevious by remember { mutableStateOf(false) }
    var calendars by remember { mutableStateOf(emptyList<DeviceCalendar>()) }
    val unconfirmed = "共享结果尚未确认。手机未保留结果内容，现在只能核对回执。不会重做操作。"

    fun idleStatus(): String? =
        when {
            registration.withdrawalPending -> checkNotNull(registration.status)
            receipts.hasPending -> unconfirmed
            else -> registration.status ?: legacy.status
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

    fun currentSubject(): MobileGrantSubject? {
        val deviceId = registration.deviceId?.takeIf { !registration.withdrawn } ?: return null
        return MobileGrantSubject(
            serverOrigin = account.api.origin.toString().removeSuffix("/"),
            accountIdentity = account.storage.identity,
            deviceId = deviceId,
            botProfile = profile,
        )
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
            context.stopMobileProfile(account, profile)
        }
        job?.cancel()
        pending = null
        pendingForegroundAction?.decision?.complete(false)
        pendingForegroundAction = null
        consent.cancel()
        selection = null
        replacing = null
        showPrevious = false
        if (activeScope != null) includeLocation = false
        activeScope = null
        calendars = emptyList()
        if (job != null) status = idleStatus()
    }

    val pairedSubject = remember(account, profile, pairRevision) { currentSubject() }
    val hasActiveV2Grants = pairedSubject != null && grantStore.activeGrantsFor(pairedSubject).isNotEmpty()
    val hasPersistentGrant = hasPersistentGrant(grantStore, pairedSubject)
    val hasPersistentBgGrant = hasPersistentBackgroundGrant(grantStore, pairedSubject)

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
                val label = uri.lastPathSegment?.substringAfterLast(':')?.ifBlank { "授权文件夹" } ?: "授权文件夹"
                runCatching {
                    folderManager.grantFolder(
                        owner = folderOwner,
                        profile = profile,
                        treeUri = uri.toString(),
                        label = label,
                        writable = true,
                        siteKey = folderSiteKey,
                        valid = valid,
                    )
                }.onSuccess {
                    grantedFolders = folderManager.listFolders(folderOwner, profile)
                    folderStatus = "已授权文件夹「${it.label}」（可读写）"
                }.onFailure {
                    folderStatus = "无法持久化该文件夹权限，请重新选择。"
                }
            }
        }

    DisposableEffect(lifecycle, account, profile) {
        val detach =
            account.attachView {
                stop(explicitUserStop = true)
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
                    availability = null
                    verifiedProfile = null
                    val handoff =
                        (operation == SharingOperation.Listen || operation == SharingOperation.ListenGrants) &&
                            shouldHandoffToBackgroundService(
                                explicitlyStopped = userStopped,
                                windowActive = job?.isActive == true,
                                windowAllowBackground = false,
                                store = grantStore,
                                subject = currentSubject(),
                            )
                    if (handoff) {
                        runCatching { MobileConnectorBackgroundService.startIfEligible(context) }
                    } else {
                        stop()
                    }
                }
            }
        lifecycle.addObserver(observer)
        onDispose {
            closeDelivery()
            detach()
            lock.close()
            lifecycle.removeObserver(observer)
            val handoff =
                (operation == SharingOperation.Listen || operation == SharingOperation.ListenGrants) &&
                    shouldHandoffToBackgroundService(
                        explicitlyStopped = userStopped,
                        windowActive = job?.isActive == true,
                        windowAllowBackground = false,
                        store = grantStore,
                        subject = currentSubject(),
                    )
            if (handoff) {
                runCatching { MobileConnectorBackgroundService.startIfEligible(context) }
            } else {
                stop()
            }
        }
    }

    // This read-only check cannot grant permission, register a device or touch the calendar or location.
    // Never gate withdrawal or verification of earlier requests on the result.
    LaunchedEffect(account, profile, lifecycle, attempt, job) {
        if (job != null || receipts.hasPending || registration.withdrawalPending) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            availability = null
            verifiedProfile = null
            val session = MobileSharingSession(context, account, profile, null, source, phone = phoneLock)
            val result = probeMobileSharingV2(session::checkAvailabilityV2)
            ensureActive()
            if (job == null && lifecycle.currentState == Lifecycle.State.RESUMED) {
                availability = result
                verifiedProfile = session.verifiedProfile?.takeIf { result.readable && it.current }
                if (status != null && SharingAvailability.entries.any { it.problem == status }) status = idleStatus()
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
        job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    calendars = withContext(Dispatchers.IO) { source.calendars() }
                    status = if (calendars.isEmpty()) "没有可读取的日历" else idleStatus()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    status = "日历暂时无法读取"
                } finally {
                    job = null
                }
            }
        job?.start()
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
    ) {
        if (job != null || lifecycle.currentState != Lifecycle.State.RESUMED) return
        require((action == SharingOperation.Listen) == (selection != null))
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
        status = when (action) {
            SharingOperation.Pair -> "正在与服务器连接器配对本机…"
            SharingOperation.Withdraw, SharingOperation.WithdrawLegacy -> "正在撤销共享权限"
            else -> null
        }
        job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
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
                            confirmForegroundAction = { req, requireConfirm ->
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
                        val paired = session.pairDeviceForGrants()
                        pairRevision++
                        if (hasPersistentBackgroundGrant(grantStore, paired)) {
                            runCatching { MobileConnectorBackgroundService.startIfEligible(context) }
                        }
                        status = "本机已配对（设备 ${paired.deviceId}），现在可直接配置细粒度自主授权。"
                        return@launch
                    }
                    if (action == SharingOperation.Verify) {
                        session.verifyPending()
                        status = idleStatus()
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
                    status = idleStatus()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: MissingMobileBinding) {
                    status = "无法确认是否已撤销共享，请在原服务器检查设备权限。"
                } catch (error: Exception) {
                    status =
                        when {
                            action == SharingOperation.Verify -> "仍无法确认上次共享，请稍后重试。"
                            withdrawPrevious && legacy.withdrawalPending -> checkNotNull(legacy.status)
                            registration.withdrawalPending || receipts.hasPending -> idleStatus()
                            error is MobileSetupProblem -> error.availability.problem
                            else -> "共享已停止，请检查网络和系统权限。"
                        }
                } finally {
                    unconfirmedAction = ledger.unconfirmed
                    activeScope = null
                    job = null
                }
            }
        job?.start()
    }

    fun listen(calendar: DeviceCalendar?) {
        if (availability?.readable != true || registration.withdrawalPending || receipts.hasPending) return
        val next = SharingScope(calendar, includeLocation)
        if (registration.deviceId == null || registration.withdrawn) {
            start(SharingOperation.Listen, next)
        } else {
            replacing = next
        }
    }

    SettingsSectionHeader("${account.api.origin.host} · $profile")
    if (availability?.readable == true && !registration.withdrawalPending && !receipts.hasPending) {
        Text(
            "此 Bot 的各个会话都能申请，每次由你确认。忙闲与位置仅在本页接收，登记保留至撤销。",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    status?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    actionStatus?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    unconfirmedAction?.let { expected ->
        Text("上次操作或回执未确认。请核对本机日历或应用提醒，勿重复创建。")
        TextButton(enabled = job == null, onClick = {
            if (ledger.settle(expected)) {
                unconfirmedAction = null
                actionStatus = null
            }
        }) { Text("已自行核对，关闭提示") }
    }
    activeScope?.let { Text(it.description) }
    if (job == null) {
        if (receipts.hasPending && !registration.withdrawalPending) {
            OutlinedButton(onClick = { start(SharingOperation.Verify) }) { Text("核对共享结果") }
        } else if (!registration.withdrawalPending && availability?.readable == true) {
            if (pairedSubject == null && availability == SharingAvailability.Ready) {
                OutlinedButton(onClick = { start(SharingOperation.Pair) }) {
                    Text("配对本机并开启细粒度自主授权")
                }
            } else if (pairedSubject != null) {
                Text(
                    "已配对设备：${pairedSubject.deviceId}（已支持按 V.2 细粒度策略自主执行与后台唤醒）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (hasActiveV2Grants && availability == SharingAvailability.Ready) {
                    OutlinedButton(onClick = { start(SharingOperation.ListenGrants) }) {
                        Text("按细粒度授权开始接收")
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
        if (!receipts.hasPending && !registration.withdrawalPending) {
            if (availability == null) SettingsProgress()
            availability?.problem?.let { Text(it) }
            if (availability != null) {
                TextButton(onClick = {
                    availability = null
                    attempt++
                }) { Text("重新检查连接器") }
            }
            if (unconfirmedAction == null) {
                MobileActionControls(chat != null && availability == SharingAvailability.Ready, checking = availability == null) {
                    val plans =
                        listOfNotNull(
                            chat?.prepare(account, profile),
                            chat?.prepare(account, profile, newChat = true),
                        )
                    if (availability == SharingAvailability.Ready && plans.isNotEmpty()) {
                        selection = ChatSelection(plans, it)
                        actionStatus = null
                    } else {
                        actionStatus = "请先核对 Bot 权限和私聊草稿，再重新选择。"
                    }
                }
            }
        }
        if (registration.deviceId != null && !registration.withdrawn) {
            TextButton(onClick = { start(SharingOperation.Withdraw) }) {
                Text(if (registration.withdrawalPending) "重试撤销共享权限" else "撤销此 Bot 的共享权限")
            }
        }
        if (previous != null && !legacy.withdrawn) {
            TextButton(onClick = { showPrevious = true }) { Text("撤销旧版共享权限") }
        }
        SettingsSectionHeader("多目录文件访问授权")
        val guidance = storageChannelGuidance(StorageDistributionChannel.DIRECT_SIDELOAD_OR_ENTERPRISE)
        Text(guidance.explanation, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        folderStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Row {
            OutlinedButton(
                enabled = folderAttempt == null && verifiedProfile?.current == true,
                onClick = {
                    val access = verifiedProfile ?: return@OutlinedButton
                    val original = MobileProfileSessions.capture(folderSiteKey, folderOwner, profile)
                    folderAttempt = {
                        access.current && original.current && account.storage.identity == folderOwner &&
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
            Row {
                Text(
                    "${folder.label} · ${if (folder.writable) "读写" else "只读"}",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                if (folder.writable) {
                    TextButton(onClick = {
                        folderManager.downgradeFolderToReadOnly(folder.id)
                        grantedFolders = folderManager.listFolders(folderOwner, profile)
                        folderStatus = "已将「${folder.label}」降为只读"
                    }) { Text("改只读") }
                }
                TextButton(onClick = {
                    folderManager.revokeFolder(folder.id)
                    grantedFolders = folderManager.listFolders(folderOwner, profile)
                    folderStatus = "已撤销「${folder.label}」目录授权"
                }) { Text("撤销") }
            }
        }
        MobileReminderList(account, profile, verifiedProfile)
        MobilePushCheck(account, profile, availability == SharingAvailability.Ready) {
            MobileSharingSession(context, account, profile, null, source).checkServerPush()
        }
    } else {
        OutlinedButton(onClick = { stop(explicitUserStop = true) }) { Text(operation.stopLabel) }
    }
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
        AlertDialog(
            onDismissRequest = { selection = null },
            title = { Text("选择 $profile 的私聊") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("${account.api.origin.toString().removeSuffix("/")} · $profile\n${choice.scope.label}")
                    Row {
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
                            hasPersistentBgGrant ->
                                "已启用持续后台授权登记，无需等待 30 秒或重新新建私聊。" +
                                    "离开当前私聊后仍按已配置范围在后台接收申请，可随时在设置或会话横幅一键撤销。"
                            hasPersistentGrant ->
                                "已启用持续前台授权登记，无需等待 30 秒或重新新建私聊。" +
                                    "当前仅在应用前台接收申请，离开或锁屏后会暂停接收，随时可一键撤销。"
                            else ->
                                "原私聊可能沿用旧工具列表。新私聊会保留原稿，先打开此 Bot 的新私聊草稿。" +
                                    "手机登记后等待约 30 秒，再由你发送。等待不保证工具可用。\n\n" +
                                    "从同意起仅在所选私聊前台接收 5 分钟。此 Bot 的其他会话也可能申请，每次操作都要单独确认。" +
                                    "结果会返回发起申请的会话，可能发给模型服务。\n\n" +
                                    "将替换原共享范围，原请求和结果可能失效。离开私聊、锁屏、停止或到期后尝试撤销临时登记，" +
                                    "服务器会清除本次请求结果。已设置的日程和提醒保留。"
                        },
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = chat != null && plan?.available() == true && availability == SharingAvailability.Ready,
                    onClick = {
                        selection = null
                        val resolvedPolicy = resolveActionWindowPolicy(grantStore, currentSubject())
                        if (plan == null ||
                            availability != SharingAvailability.Ready ||
                            registration.withdrawalPending ||
                            receipts.hasPending ||
                            ledger.unconfirmed != null ||
                            chat?.start(
                                plan = plan,
                                scope = choice.scope,
                                windowPolicy = resolvedPolicy,
                                unlocked = phoneLock::unlocked,
                                persistentRegistration = hasPersistentGrant || resolvedPolicy.isIndefinite,
                            ) != true
                        ) {
                            actionStatus = "当前无法在该私聊接收申请，请核对权限与未完成的操作。"
                        }
                    },
                ) { Text(if (hasPersistentGrant) "前往私聊并持续接收" else "前往私聊，接收 5 分钟") }
            },
            dismissButton = { TextButton(onClick = { selection = null }) { Text("取消") } },
        )
    }
    replacing?.let { next ->
        AlertDialog(
            onDismissRequest = { replacing = null },
            title = { Text("替换 $profile 的共享范围？") },
            text = {
                Text("${account.api.origin.host}\n\n${next.description}\n\n原有请求和结果可能失效。")
            },
            confirmButton = {
                TextButton(onClick = {
                    replacing = null
                    start(SharingOperation.Listen, next)
                }) { Text("替换并接收") }
            },
            dismissButton = { TextButton(onClick = { replacing = null }) { Text("取消") } },
        )
    }
    if (showPrevious) {
        AlertDialog(
            onDismissRequest = { showPrevious = false },
            title = { Text("撤销旧版共享权限？") },
            text = {
                Text(
                    "${account.api.origin.host} · ${account.api.authProvider.orEmpty()} · $profile\n" +
                        "仅在此前用同一账号向此 Bot 共享过日历时继续。服务器可能保留或新增一条没有权限的设备记录。",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showPrevious = false
                    start(SharingOperation.WithdrawLegacy)
                }) { Text("撤销") }
            },
            dismissButton = { TextButton(onClick = { showPrevious = false }) { Text("取消") } },
        )
    }
    pending?.let { request ->
        val range = request.review.range
        val seconds = secondsRemaining(request.review.deadline)
        val format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX").withZone(range.zone)
        val from = format.format(Instant.ofEpochMilli(range.start))
        val until = format.format(Instant.ofEpochMilli(range.end))
        AlertDialog(
            onDismissRequest = { request.decision.complete(false) },
            title = { Text("向 $profile 共享本次忙闲？") },
            text = {
                Text(
                    "${account.api.origin.host} · ${request.calendar}\n$from\n至 $until\n仅发送忙闲和时区 · $seconds 秒",
                )
            },
            confirmButton = { TextButton(enabled = seconds > 0L, onClick = { request.decision.complete(true) }) { Text("仅允许这次") } },
            dismissButton = { TextButton(onClick = { request.decision.complete(false) }) { Text("拒绝") } },
        )
    }
    pendingDelivery?.let { prompt ->
        AlertDialog(
            onDismissRequest = { prompt.choice.complete(ResultDeliveryChoice.CANCEL) },
            title = { Text("服务器还没有确认结果") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("${account.api.origin.host} · $profile · ${prompt.capability.label}")
                    Text("手机操作已完成。再次发送原结果不会重做操作，可能触发后续通知。")
                    Text("关闭后只能核对回执。")
                }
            },
            confirmButton = {
                TextButton(onClick = { prompt.choice.complete(ResultDeliveryChoice.RESUBMIT) }) { Text("发送原结果") }
            },
            dismissButton = {
                Column {
                    TextButton(onClick = { prompt.choice.complete(ResultDeliveryChoice.CHECK) }) { Text("仅核对") }
                    TextButton(onClick = { prompt.choice.complete(ResultDeliveryChoice.CANCEL) }) { Text("关闭") }
                }
            },
        )
    }
    pendingForegroundAction?.let { fg ->
        AlertDialog(
            onDismissRequest = { fg.decision.complete(false) },
            title = { Text("确认 $profile 执行手机操作？") },
            text = {
                Text("${account.api.origin.host} · ${fg.request.operation}\n\n${fg.requireConfirmation.detail}")
            },
            confirmButton = {
                TextButton(onClick = { fg.decision.complete(true) }) { Text("允许本次") }
            },
            dismissButton = {
                TextButton(onClick = { fg.decision.complete(false) }) { Text("拒绝") }
            },
        )
    }
}
