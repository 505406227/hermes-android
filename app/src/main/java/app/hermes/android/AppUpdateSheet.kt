package app.hermes.android

import android.content.Intent
import android.content.res.Resources
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun rememberAppUpdates(): AppUpdates? {
    val context = LocalContext.current.applicationContext
    return remember(context) { AndroidUpdates.get(context) }
}

@Composable
internal fun AboutClientLabel(compact: Boolean = false) {
    Text(stringResource(if (compact) R.string.parity_start_about else R.string.parity_setup_about))
    UpdateDot(Modifier.padding(start = 6.dp))
}

@Composable
internal fun UpdateDot(
    modifier: Modifier = Modifier,
    updates: AppUpdates? = rememberAppUpdates(),
) {
    if (updates == null) return
    val state by updates.state.collectAsState()
    val visible = state.release != null
    val dot: @Composable () -> Unit = {
        Box(
            Modifier
                .size(7.dp)
                .background(MaterialTheme.colorScheme.primary, CircleShape)
                .testTag("update-dot")
                .semantics { contentDescription = "有新版本" },
        )
    }
    if (rememberReducedMotion()) {
        if (visible) Box(modifier) { dot() }
    } else {
        AnimatedVisibility(visible, modifier, enter = fadeIn() + scaleIn(), exit = fadeOut()) { dot() }
    }
}

/** Compact single-line H07 update notice row placed in Left Drawer above Settings footer. */
@Composable
internal fun SidebarUpdateBanner(
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    updates: AppUpdates? = rememberAppUpdates(),
) {
    val activeUpdates = updates ?: return
    val state by activeUpdates.state.collectAsState()
    val target = state.release ?: return
    if (state.stage == UpdateStage.Blocked) return
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    val resources = LocalResources.current
    val versionLabels =
        remember(target.version, target.code, activeUpdates.installedVersionCode, resources) {
            resolveUpdateVersionLabels(
                currentVersionName = BuildConfig.VERSION_NAME,
                currentVersionCode = activeUpdates.installedVersionCode,
                latestVersionName = target.version,
                latestVersionCode = target.code,
                resources = resources,
            )
        }
    val label =
        when (state.stage) {
            UpdateStage.Ready -> versionLabels.bannerReadyLabel
            UpdateStage.Downloading -> "下载更新中 · ${state.progress}%"
            UpdateStage.Paused -> "更新已暂停 · ${state.progress}%"
            else -> versionLabels.bannerAvailableLabel
        }
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp)
                .heightIn(min = HandTarget)
                .clip(shape)
                .background(scheme.primaryContainer, shape)
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag("sidebar-update-banner"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HermesIconGlyph(HermesIcon.Download, null, size = 17.dp, tint = scheme.onPrimaryContainer)
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.tabular(),
            fontWeight = FontWeight.Medium,
            color = scheme.onPrimaryContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        AppIcon(AppIconName.ChevronRight, size = 15.dp, tint = scheme.onPrimaryContainer)
    }
}

private enum class CheckStatus { Current, Unavailable }

internal fun updateAccessHint(
    route: NetworkEnvironment,
    state: ServiceState,
    action: String,
    resources: Resources,
): String? =
    when {
        route.accessIssue == ServiceIssue.APP_RESTRICTED -> "此应用联网受限。请检查系统联网设置。"
        route.kind == RouteKind.NONE -> "手机离线。联网后重试。"
        route.captive -> "请先完成网络登录。"
        route.internet == false -> "当前网络无法访问互联网。请切换网络。"
        state.issue == ServiceIssue.RATE_LIMITED ->
            "GitHub ${action}请求已达上限。${serverRetryHint(resources, state.retryAtMs) ?: "请稍后重试"}。"
        state.issue == ServiceIssue.SERVER ->
            "GitHub ${action}暂时无法响应。${serverRetryHint(resources, state.retryAtMs) ?: "请稍后重试"}。"
        state.issue == ServiceIssue.DNS -> "无法解析 GitHub 地址。请检查网络。"
        state.issue == ServiceIssue.TLS -> "无法安全连接 GitHub。请检查网络和系统时间。"
        state.issue == ServiceIssue.TIMEOUT -> "连接 GitHub 超时。请重试。"
        state.issue == ServiceIssue.INTERRUPTED -> "连接中断。请重试。"
        state.issue == ServiceIssue.CONNECTION -> "无法连接 GitHub。请检查网络。"
        else -> null
    }

internal const val UPDATE_DOWNLOAD_POLICY =
    "仅在非计费网络自动下载，安装前由你确认。关闭「自动下载更新」后仍会向 GitHub 检查新版本。"

@Composable
internal fun AppUpdateEntry(
    updates: AppUpdates,
    home: Boolean,
) {
    val state by updates.state.collectAsState()
    val automatic by updates.automatic.collectAsState()
    val target = state.release
    var show by rememberSaveable { mutableStateOf(false) }
    if (!home) {
        ProfileSettingsRow("应用更新", index = 2, count = 3, trailing = {
            val text =
                when {
                    state.stage == UpdateStage.Ready -> "待安装"
                    state.stage == UpdateStage.Downloading -> if (state.progress == 100) "检查安装包" else "${state.progress}%"
                    state.stage == UpdateStage.Paused -> "已暂停"
                    target != null -> "${target.version}（${target.code}）"
                    else -> null
                }
            if (text != null) Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }) { show = true }
    } else if (target != null) {
        val label =
            when (state.stage) {
                UpdateStage.Ready -> "更新已就绪"
                UpdateStage.Downloading -> if (state.progress == 100) "检查安装包" else "下载更新"
                UpdateStage.Paused -> "更新已暂停"
                else -> "有新版本"
            }
        val value =
            if (state.stage == UpdateStage.Downloading &&
                state.progress < 100
            ) {
                "${state.progress}%"
            } else {
                "${target.version}（${target.code}）"
            }
        SettingsHomeRow(label, R.drawable.ic_download, value = value) { show = true }
    }
    // Keep the sheet alive when the offer changes or its home shortcut disappears.
    if (show) AppUpdateSheet(updates, state, automatic) { show = false }
}

/** Search only opens this sheet. The manual check and any download remain separate actions. */
@Composable
internal fun AppUpdateSheet(
    updates: AppUpdates,
    dismiss: () -> Unit,
) {
    val state by updates.state.collectAsState()
    val automatic by updates.automatic.collectAsState()
    AppUpdateSheet(updates, state, automatic, dismiss)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppUpdateSheet(
    updates: AppUpdates,
    state: AppUpdateState,
    automatic: Boolean,
    dismiss: () -> Unit,
) {
    SelfAppControlGuard.ProtectScreen()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val browser = LocalUriHandler.current
    val scheme = MaterialTheme.colorScheme
    val target = state.release
    val resources = LocalResources.current
    val versionLabels =
        remember(target?.version, target?.code, updates.installedVersionCode, resources) {
            target?.let {
                resolveUpdateVersionLabels(
                    currentVersionName = BuildConfig.VERSION_NAME,
                    currentVersionCode = updates.installedVersionCode,
                    latestVersionName = it.version,
                    latestVersionCode = it.code,
                    resources = resources,
                )
            }
        }
    val export = rememberDiagnosticExport(updates = updates)
    var feedback by rememberSaveable { mutableStateOf<CheckStatus?>(null) }
    var installProblem by rememberSaveable(target?.fileId) { mutableStateOf<String?>(null) }
    var manualCheck by remember { mutableStateOf(false) }
    val checking = state.checking || manualCheck
    val downloading = state.stage == UpdateStage.Downloading
    val routes = remember(updates.services, context) { updates.services.watchNetwork(context) }
    val route by routes.collectAsStateWithLifecycle(initialValue = updates.services.network)
    val metadata = rememberServiceState(updates.services, UpdateTargets.metadata)

    fun checkNow() {
        installProblem = null
        feedback = null
        if (manualCheck) return
        manualCheck = true
        scope.launch {
            try {
                feedback =
                    when {
                        !updates.check().await() -> CheckStatus.Unavailable
                        updates.state.value.release == null -> CheckStatus.Current
                        else -> null
                    }
            } finally {
                manualCheck = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 20.dp)
                .testTag("update-sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LauncherArtwork(46.dp)
                Column(Modifier.weight(1f)) {
                    Text("应用更新", style = MaterialTheme.typography.titleLarge)
                    Text(
                        versionLabels?.currentLabel ?: resolveCurrentVersionLabel(BuildConfig.VERSION_NAME, resources),
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium.tabular(),
                    )
                }
            }

            val checkLabel = if (manualCheck) "检查中" else "检查更新"
            val cardShape = RoundedCornerShape(16.dp)
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(cardShape)
                        .background(scheme.surfaceContainerLow, cardShape)
                        .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (feedback != null) {
                    val unavailable = feedback == CheckStatus.Unavailable
                    val message =
                        when {
                            unavailable -> updateAccessHint(route, metadata, "版本接口", resources) ?: "暂时无法检查更新。请稍后重试。"
                            target == null -> "已是最新版本"
                            else -> null
                        }
                    if (message != null) {
                        SettingsNoticeCard(
                            text = message,
                            tone = if (unavailable) HermesBadgeTone.Danger else HermesBadgeTone.Success,
                        )
                    }
                }
                if (target == null) {
                    HermesButton(checkLabel, ::checkNow, Modifier.fillMaxWidth(), enabled = !manualCheck)
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.weight(1f)) {
                            val offerTitle = versionLabels?.offerTitle ?: resolveNewVersionTitle(target.version, resources)
                            Text(
                                offerTitle,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            versionLabels?.offerDetail?.let { detail ->
                                Text(
                                    detail,
                                    color = scheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall.tabular(),
                                )
                            }
                        }
                        HermesButton(
                            text = checkLabel,
                            onClick = ::checkNow,
                            style = HermesButtonStyle.Text,
                            enabled = !manualCheck && !downloading,
                        )
                    }
                    val cleanedNotes =
                        remember(target.notes) {
                            target.notes
                                .lines()
                                .map { it.trim().replace(Regex("""^(?:[-*•]+|#+\s*)\s*"""), "").trim() }
                                .filter(String::isNotEmpty)
                        }
                    if (cleanedNotes.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            cleanedNotes.forEach { line ->
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Box(Modifier.padding(top = 8.dp).size(5.dp).background(scheme.primary, CircleShape))
                                    Text(line, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurface)
                                }
                            }
                        }
                    }
                    if (state.stage == UpdateStage.Blocked) {
                        val reason =
                            when (state.issue) {
                                UpdateIssue.Signer, UpdateIssue.InstalledSigner -> "签名不匹配，无法安装"
                                UpdateIssue.Sdk -> "此版本需要更新的 Android 系统"
                                UpdateIssue.Withdrawn -> "该版本安装包已撤回，请点击「检查更新」获取最新可用版本"
                                else -> "安装包与当前应用不匹配"
                            }
                        SettingsNoticeCard(text = reason, tone = HermesBadgeTone.Danger)
                    } else {
                        key(target.fileId) {
                            UpdatePackageActions(updates, target, state, route, checking, installProblem ?: state.installError) { message ->
                                feedback = null
                                installProblem = message
                            }
                        }
                    }
                }
            }

            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(cardShape)
                        .background(scheme.surfaceContainerLow, cardShape)
                        .padding(horizontal = 14.dp, vertical = 6.dp),
            ) {
                ProfileSettingSwitch(
                    title = "自动下载更新",
                    checked = automatic,
                    onCheckedChange = {
                        feedback = null
                        updates.setAutomatic(it)
                    },
                )
            }

            val failed = state.issue != null || state.stage == UpdateStage.Recheck || state.installError != null
            if ((feedback == CheckStatus.Unavailable && !checking) ||
                failed ||
                (state.stage == UpdateStage.Ready && (installProblem != null || state.installError != null))
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(DIAGNOSTIC_EXPORT_NOTICE, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        HermesButton(text = "导出诊断日志", onClick = export, style = HermesButtonStyle.Text)
                        HermesButton(
                            text = "GitHub ↗",
                            style = HermesButtonStyle.Text,
                            onClick = {
                                runCatching { browser.openUri(target?.page ?: "$ClientProject/releases/latest") }
                                    .onFailure {
                                        android.widget.Toast
                                            .makeText(context, "无法打开浏览器", android.widget.Toast.LENGTH_SHORT)
                                            .show()
                                    }
                            },
                        )
                    }
                }
            }
        }
    }
}

internal const val INSTALL_PREPARING_BROADCAST_TIMEOUT_MS: Long = 10_000L

internal fun shouldResetPreparingInstallOnResume(
    preparingInstall: Boolean,
    localBusy: Boolean,
    activeReleaseMatches: Boolean,
    pausedAfterPreparing: Boolean,
): Boolean = preparingInstall && !localBusy && activeReleaseMatches && pausedAfterPreparing

@Composable
private fun UpdatePackageActions(
    updates: AppUpdates,
    target: ClientRelease,
    state: AppUpdateState,
    route: NetworkEnvironment,
    checking: Boolean,
    problem: String?,
    onProblem: (String?) -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scheme = MaterialTheme.colorScheme
    val online = route.mayHaveInternet
    val asset = remember(target.fileId) { UpdateTargets.asset(target.apkUrl) }
    val observed = rememberServiceState(updates.services, asset)
    val mayDownload = online && updates.services.mayRead(asset, manual = true)
    var refresh by remember { mutableStateOf(0) }
    var networkSwitchedNotice by remember { mutableStateOf<String?>(null) }
    val unmetered = remember(route, state.stage, refresh) { online && updates.unmetered() }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var pausedAfterPreparing by remember(target.fileId) { mutableStateOf(false) }

    // Reset stuck preparingInstall if the system installer broadcast was dropped or the user returned via ON_RESUME.
    DisposableEffect(lifecycle, target.fileId, busy) {
        val observer =
            LifecycleEventObserver { _, event ->
                val snap = updates.state.value
                val matches = snap.release?.fileId == target.fileId && snap.stage == UpdateStage.Ready
                when (event) {
                    Lifecycle.Event.ON_PAUSE -> {
                        if (matches && (busy || snap.preparingInstall)) {
                            pausedAfterPreparing = true
                        }
                    }
                    Lifecycle.Event.ON_RESUME -> {
                        val shouldReset =
                            shouldResetPreparingInstallOnResume(
                                preparingInstall = snap.preparingInstall,
                                localBusy = busy,
                                activeReleaseMatches = matches,
                                pausedAfterPreparing = pausedAfterPreparing,
                            )
                        pausedAfterPreparing = false
                        if (shouldReset) {
                            updates.setPreparingInstall(target, false)
                        }
                    }
                    else -> Unit
                }
            }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(target.fileId, state.stage, state.preparingInstall, busy) {
        if (state.stage != UpdateStage.Ready || !state.preparingInstall || busy) return@LaunchedEffect
        delay(INSTALL_PREPARING_BROADCAST_TIMEOUT_MS)
        val snap = updates.state.value
        if (snap.release?.fileId == target.fileId && snap.stage == UpdateStage.Ready && snap.preparingInstall && !busy) {
            pausedAfterPreparing = false
            updates.setPreparingInstall(target, false)
            onProblem("未能收到系统安装确认回调，请重试")
        }
    }

    fun report(
        step: UpdateStep,
        failure: Exception,
        message: String,
    ) {
        updates.installEvent(step, target, failure)
        onProblem(message)
    }

    fun openInstaller() {
        if (busy) return
        scope.launch {
            busy = true
            updates.setPreparingInstall(target, true)
            try {
                val file = updates.forInstaller(target)
                if (file == null) {
                    updates.setPreparingInstall(target, false)
                    return@launch
                }
                val shouldInstall =
                    lifecycle.withResumed {
                        val snap = updates.state.value
                        snap.release?.fileId == target.fileId &&
                            snap.stage == UpdateStage.Ready &&
                            !updates.isWithdrawn(target.fileId) &&
                            file.exists()
                    }
                if (!shouldInstall) {
                    updates.setPreparingInstall(target, false)
                    return@launch
                }
                try {
                    withContext(Dispatchers.IO) {
                        AndroidUpdates.installViaSession(context.applicationContext, file, target)
                    }
                    updates.installEvent(UpdateStep.Installer, target)
                } catch (fallbackReason: Exception) {
                    if (fallbackReason is CancellationException) throw fallbackReason
                    if (fallbackReason is SecurityException || fallbackReason is UnsupportedOperationException) {
                        runCatching {
                            context.startActivity(AndroidUpdates.installation(context, file))
                            updates.setPreparingInstall(target, false)
                            updates.installEvent(UpdateStep.Installer, target)
                        }.onFailure { err ->
                            updates.setPreparingInstall(target, false)
                            report(UpdateStep.Installer, err as? Exception ?: fallbackReason, "未能打开安装器")
                        }
                    } else {
                        updates.setPreparingInstall(target, false)
                        report(UpdateStep.Installer, fallbackReason, "未能启动系统安装会话，请重试")
                    }
                }
            } catch (cancelled: CancellationException) {
                updates.setPreparingInstall(target, false)
                throw cancelled
            } catch (failure: RuntimeException) {
                updates.setPreparingInstall(target, false)
                report(UpdateStep.Installer, failure, "未能打开安装器")
            } finally {
                busy = false
            }
        }
    }

    // Recover seamlessly if Android 14+ restarted the process while toggling unknown app sources permission.
    LaunchedEffect(target.fileId, state.stage) {
        if (state.stage == UpdateStage.Ready && updates.pendingInstallFileId() == target.fileId) {
            updates.consumePendingInstallIfMatches(target.fileId)
            if (runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)) {
                openInstaller()
            }
        }
    }

    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (updates.state.value.release
                    ?.fileId != target.fileId
            ) {
                return@rememberLauncherForActivityResult
            }
            updates.consumePendingInstallIfMatches(target.fileId)
            try {
                if (context.packageManager.canRequestPackageInstalls()) {
                    openInstaller()
                } else {
                    report(UpdateStep.Permission, UpdateFailure(UpdateIssue.Permission), "安装包已保留，允许安装后可继续")
                }
            } catch (failure: RuntimeException) {
                report(UpdateStep.Permission, failure, "未能检查安装权限")
            }
        }

    fun install() {
        try {
            if (context.packageManager.canRequestPackageInstalls()) {
                updates.consumePendingInstallIfMatches(target.fileId)
                openInstaller()
            } else {
                updates.markPendingInstallAfterPermission(target.fileId)
                permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
            }
        } catch (failure: RuntimeException) {
            updates.consumePendingInstallIfMatches(target.fileId)
            report(UpdateStep.Permission, failure, "未能打开安装权限设置")
        }
    }

    if (state.stage == UpdateStage.Downloading) {
        val total = if (state.totalBytes > 0L) state.totalBytes else target.bytes
        val done = state.downloadedBytes.coerceIn(0L, total)
        val speed = AndroidUpdates.formatTransferSpeed(state.bytesPerSecond)
        val verifying = state.progress >= 100
        val transferLabel =
            if (verifying) {
                "正在校验安装包…"
            } else {
                buildString {
                    append("${AndroidUpdates.formatTransferBytes(done)} / ${AndroidUpdates.formatTransferBytes(total)}")
                    if (speed.isNotEmpty()) append(" · $speed")
                }
            }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (verifying) {
                    LinearProgressIndicator(modifier = Modifier.weight(1f), trackColor = scheme.surfaceContainerHighest)
                } else {
                    LinearProgressIndicator(
                        progress = { state.progress / 100f },
                        modifier = Modifier.weight(1f),
                        trackColor = scheme.surfaceContainerHighest,
                    )
                }
                Text(
                    "${state.progress}%",
                    style = MaterialTheme.typography.labelLarge.tabular(),
                    color = scheme.primary,
                )
            }
            Text(
                transferLabel,
                style = MaterialTheme.typography.bodySmall.tabular(),
                color = scheme.onSurfaceVariant,
            )
            if (!verifying) {
                HermesButton(
                    text = "暂停下载",
                    style = HermesButtonStyle.Tonal,
                    onClick = { updates.pauseManualDownload(target.fileId) },
                    modifier = Modifier.fillMaxWidth().testTag("update-pause"),
                )
            }
        }
        return
    }

    val ready = state.stage == UpdateStage.Ready
    val recheck = state.stage == UpdateStage.Recheck
    val paused = state.stage == UpdateStage.Paused
    val preparing = ready && (busy || state.preparingInstall)
    val resume = paused || state.progress in 1..99
    val size = AndroidUpdates.formatTransferBytes(target.bytes)
    val action =
        when {
            preparing -> "正在校验并准备安装…"
            ready -> "立即安装"
            recheck -> "重新检查安装包"
            else ->
                (if (online && !unmetered) "用流量" else "") +
                    when {
                        paused && state.progress in 1..99 -> "继续下载 · ${state.progress}%"
                        paused -> "继续下载 · $size"
                        resume -> "继续下载 · ${state.progress}%"
                        state.stage == UpdateStage.Retry -> "重新下载 · $size"
                        else -> "下载更新 · $size"
                    }
        }
    val noticeEntry: Pair<String, HermesBadgeTone>? =
        when {
            ready && problem != null -> problem to HermesBadgeTone.Danger
            networkSwitchedNotice != null -> networkSwitchedNotice!! to HermesBadgeTone.Warning
            state.stage == UpdateStage.LowSpace -> "手机存储空间不足" to HermesBadgeTone.Danger
            state.issue == UpdateIssue.Digest -> "安装包校验未通过，请重新下载" to HermesBadgeTone.Danger
            state.issue == UpdateIssue.Missing -> "找不到安装包，请重新下载" to HermesBadgeTone.Danger
            state.issue == UpdateIssue.Move -> "未能保存安装包" to HermesBadgeTone.Danger
            recheck -> "未能确认安装包是否完整" to HermesBadgeTone.Warning
            !mayDownload ->
                (updateAccessHint(route, observed, "下载", LocalResources.current) ?: "暂时无法下载。请稍后重试。") to
                    HermesBadgeTone.Warning
            state.stage == UpdateStage.Retry -> {
                val retryHint = updateAccessHint(route, observed, "下载", LocalResources.current)
                when {
                    retryHint != null -> retryHint to HermesBadgeTone.Warning
                    !resume -> "下载未完成" to HermesBadgeTone.Danger
                    else -> null
                }
            }
            else -> null
        }
    if (preparing) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), trackColor = scheme.surfaceContainerHighest)
    } else if (paused && state.progress !in 1..99) {
        Text(
            "已暂停",
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
    } else if (state.progress in 1..99) {
        val total = if (state.totalBytes > 0L) state.totalBytes else target.bytes
        val done = state.downloadedBytes.coerceIn(0L, total)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                LinearProgressIndicator(
                    progress = { state.progress / 100f },
                    modifier = Modifier.weight(1f),
                    trackColor = scheme.surfaceContainerHighest,
                )
                Text(
                    "${state.progress}%",
                    style = MaterialTheme.typography.labelLarge.tabular(),
                    color = scheme.onSurfaceVariant,
                )
            }
            Text(
                "已暂停 · ${AndroidUpdates.formatTransferBytes(done)} / ${AndroidUpdates.formatTransferBytes(total)}",
                style = MaterialTheme.typography.bodySmall.tabular(),
                color = scheme.onSurfaceVariant,
            )
        }
    }
    if (noticeEntry != null) {
        SettingsNoticeCard(text = noticeEntry.first, tone = noticeEntry.second)
    }
    HermesButton(
        action,
        onClick = {
            onProblem(null)
            networkSwitchedNotice = null
            when {
                ready -> install()
                else -> {
                    val nowUnmetered = online && updates.unmetered()
                    if (!recheck && unmetered && !nowUnmetered) {
                        refresh++
                        networkSwitchedNotice = "当前已切换为计费网络，再次点击确认用流量下载"
                    } else {
                        if (!recheck && nowUnmetered != unmetered) refresh++
                        busy = true
                        scope.launch {
                            try {
                                updates.request(target, allowMetered = !recheck && !nowUnmetered).await()
                            } finally {
                                refresh++
                                busy = false
                            }
                        }
                    }
                }
            }
        },
        modifier = Modifier.fillMaxWidth().testTag("update-install"),
        leadingIcon = if (ready || recheck) null else AppIconName.Download,
        // Local verification and installation don't need an answer from GitHub.
        enabled = !busy && !preparing && (ready || recheck || (mayDownload && !checking)),
    )
}
